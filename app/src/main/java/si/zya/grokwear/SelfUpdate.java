package si.zya.grokwear;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Self-hosted on-watch APK updater for PW builds (grokwear.dev-env.online).
 * Modeled after Folio's fail-closed updater:
 * - HTTPS-only on the exact expected host, with redirects disabled.
 * - Mandatory 64-hex SHA-256 verification and bounded size ceiling (32 MiB).
 * - Pre-install archive verification: packageName, non-downgrade versionCode, and signing cert SHA-256 match.
 * - Reuses verified cached APK across Android's "Allow unknown apps" settings round-trip.
 * - Anonymous requests only: no account, chat, token, or device identifiers are sent.
 */
final class SelfUpdate {
    private SelfUpdate(){}

    static final String EXPECTED_HOST="grokwear.dev-env.online";
    static final String MANIFEST_URL="https://"+EXPECTED_HOST+"/releases/latest.json";
    static final long MAX_MANIFEST_BYTES=128L*1024;
    static final long MAX_APK_BYTES=32L*1024*1024;
    static final long DAY_MS=24L*60*60*1000;
    static final long RETRY_MS=60L*60*1000;
    static final String ACTION_INSTALL_RESULT="si.zya.grokwear.ACTION_SELF_UPDATE_RESULT";

    private static final String PREFS="grokwear_self_update";
    private static final String UPDATES_DIR="updates";
    private static final AtomicBoolean CHECK_RUNNING=new AtomicBoolean();
    private static final AtomicBoolean DOWNLOAD_RUNNING=new AtomicBoolean();
    private static OkHttpClient client;
    private static volatile InstallStatusListener activeInstallListener;

    static final class ReleaseInfo {
        final int versionCode;
        final String versionName,apkUrl,sha256,publishedAt;
        final long sizeBytes;
        final List<String> changelog;
        ReleaseInfo(int versionCode,String versionName,String apkUrl,String sha256,long sizeBytes,String publishedAt,List<String> changelog){
            this.versionCode=versionCode;
            this.versionName=versionName;
            this.apkUrl=apkUrl;
            this.sha256=sha256;
            this.sizeBytes=sizeBytes;
            this.publishedAt=publishedAt;
            this.changelog=Collections.unmodifiableList(new ArrayList<>(changelog));
        }
    }

    interface CheckCallback {
        void onResult(ReleaseInfo info,String error);
    }

    interface DownloadCallback {
        void onProgress(long downloaded,long total);
        void onReady(File apkFile);
        void onError(String message);
    }

    interface InstallStatusListener {
        void onInstallMessage(String message);
    }

    static final class InstallResult {
        final boolean launched,needsPermission;
        final String message;
        InstallResult(boolean launched,boolean needsPermission,String message){
            this.launched=launched;this.needsPermission=needsPermission;this.message=message;
        }
    }

    /** Parses and validates a release manifest JSON string; returns null if any security invariant fails. */
    static ReleaseInfo parseManifest(String rawJson){
        if(rawJson==null||rawJson.trim().isEmpty())return null;
        try{
            JSONObject obj=new JSONObject(rawJson);
            int code=obj.optInt("versionCode",-1);
            if(code<=0)return null;
            String name=safeLine(obj.optString("versionName",""),64);
            if(name.isEmpty())return null;
            String apkUrl=obj.optString("apkUrl","").trim();
            if(!isAllowedDownloadUrl(apkUrl))return null;
            String sha=obj.optString("sha256","").trim().toLowerCase(Locale.ROOT);
            if(!isValidSha256(sha))return null;
            long size=obj.optLong("sizeBytes",0);
            if(size<0||size>MAX_APK_BYTES)return null;
            String published=safeLine(obj.optString("publishedAt",""),64);
            List<String> notes=new ArrayList<>();
            JSONArray arr=obj.optJSONArray("changelog");
            if(arr!=null){
                for(int i=0;i<Math.min(arr.length(),8);i++){
                    String line=safeLine(arr.optString(i,""),160);
                    if(!line.isEmpty())notes.add(line);
                }
            }
            return new ReleaseInfo(code,name,apkUrl,sha,size,published,notes);
        }catch(Exception malformed){
            return null;
        }
    }

    static boolean isValidSha256(String value){
        if(value==null||value.length()!=64)return false;
        for(int i=0;i<64;i++){
            char c=value.charAt(i);
            if(!((c>='0'&&c<='9')||(c>='a'&&c<='f')))return false;
        }
        return true;
    }

    /** Enforces HTTPS on the exact expected host, default port, under /releases/*.apk, with no path traversal. */
    static boolean isAllowedDownloadUrl(String url){
        if(url==null||url.isEmpty()||url.length()>512)return false;
        try{
            URI uri=URI.create(url);
            if(!"https".equalsIgnoreCase(uri.getScheme()))return false;
            if(uri.getUserInfo()!=null)return false;
            if(uri.getHost()==null||!EXPECTED_HOST.equalsIgnoreCase(uri.getHost()))return false;
            int port=uri.getPort();
            if(port!=-1&&port!=443)return false;
            String path=uri.getRawPath();
            if(path==null||!path.startsWith("/releases/")||!path.endsWith(".apk"))return false;
            if(path.contains("..")||path.contains("//")||path.contains("\\")||path.contains("%2e")||path.contains("%2E")||path.contains("%2f")||path.contains("%2F"))return false;
            return uri.getRawQuery()==null&&uri.getRawFragment()==null;
        }catch(IllegalArgumentException invalid){
            return false;
        }
    }

    static boolean isNewer(ReleaseInfo info,int currentVersionCode){
        return info!=null&&info.versionCode>currentVersionCode;
    }

    static String safeCacheFileName(ReleaseInfo info){
        String safeVer=info.versionName.replaceAll("[^A-Za-z0-9._-]","_").replaceAll("\\.{2,}","_");
        if(safeVer.isEmpty())safeVer="update";
        if(safeVer.length()>32)safeVer=safeVer.substring(0,32);
        return "grokwear-"+safeVer+"-b"+info.versionCode+".apk";
    }

    static boolean certsIntersect(Set<String> installed,Set<String> candidate){
        if(installed==null||candidate==null||installed.isEmpty()||candidate.isEmpty())return false;
        for(String digest:candidate)if(installed.contains(digest))return true;
        return false;
    }

    static String formatSize(long bytes){
        if(bytes<=0)return "";
        if(bytes<1024*1024)return Math.max(1,(bytes+512)/1024)+" KB";
        return String.format(Locale.ROOT,"%.1f MB",bytes/(1024.0*1024.0));
    }

    private static String safeLine(String raw,int max){
        if(raw==null)return "";
        StringBuilder out=new StringBuilder();
        for(int i=0;i<raw.length()&&out.length()<max;i++){
            char c=raw.charAt(i);
            if(c>=32&&c!=127)out.append(c);
        }
        return out.toString().trim();
    }

    private static SharedPreferences prefs(Context context){
        return context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE);
    }

    /** Clears cached self-update state when Update check is switched off. */
    static void forget(Context context){
        try{prefs(context).edit().remove("manifest_json").remove("etag").remove("last_ms").remove("failed_ms").apply();}
        catch(RuntimeException ignored){}
    }

    /** Cached newer PW release if Update check is enabled, or null. */
    static ReleaseInfo available(Context context){
        if(!UpdateCheck.enabled(context))return null;
        return cachedNewer(context);
    }

    /** Cached newer PW release regardless of the auto-check toggle (for manual check UI). */
    static ReleaseInfo cachedNewer(Context context){
        try{
            ReleaseInfo info=parseManifest(prefs(context).getString("manifest_json",""));
            return isNewer(info,BuildConfig.VERSION_CODE)?info:null;
        }catch(RuntimeException unavailable){
            return null;
        }
    }

    static boolean isDownloading(){return DOWNLOAD_RUNNING.get();}

    /** Returns an already-downloaded, SHA-256 + signature verified APK for this release, or null. */
    static File cachedVerifiedApk(Context context,ReleaseInfo info){
        if(info==null)return null;
        Context app=context.getApplicationContext();
        File target=new File(new File(app.getCacheDir(),UPDATES_DIR),safeCacheFileName(info));
        if(!target.isFile())return null;
        if(!verifyFileSha256(target,info.sha256))return null;
        return verifyApkMatchesInstalled(app,target,info.versionCode)?target:null;
    }

    /** Background daily check (respects UpdateCheck.enabled). Calls changed on the main thread when newer status changes. */
    static void maybeCheck(Context context,Runnable changed){
        final Context app=context.getApplicationContext();
        if(!UpdateCheck.enabled(app))return;
        long last,failed;
        try{last=prefs(app).getLong("last_ms",0);failed=prefs(app).getLong("failed_ms",0);}
        catch(RuntimeException unavailable){return;}
        if(!UpdateCheck.due(last,failed,System.currentTimeMillis())||!CHECK_RUNNING.compareAndSet(false,true))return;
        Thread thread=new Thread(()->{
            try{
                ReleaseInfo before=available(app);
                int beforeCode=before==null?0:before.versionCode;
                String savedEtag=prefs(app).getString("etag","");
                FetchResult res=fetchManifest(savedEtag);
                if(res==null){markFailed(app);return;}
                SharedPreferences.Editor edit=prefs(app).edit().putLong("last_ms",System.currentTimeMillis()).remove("failed_ms");
                if(!res.notModified){
                    if(res.rawJson==null){markFailed(app);return;}
                    edit.putString("manifest_json",res.rawJson);
                    if(res.etag!=null&&!res.etag.isEmpty())edit.putString("etag",res.etag);
                }
                edit.apply();
                ReleaseInfo after=available(app);
                int afterCode=after==null?0:after.versionCode;
                if(afterCode!=beforeCode&&changed!=null)new Handler(Looper.getMainLooper()).post(changed);
            }catch(Exception ignored){
                markFailed(app);
            }finally{
                CHECK_RUNNING.set(false);
            }
        },"grok-self-update-check");
        thread.setDaemon(true);
        thread.start();
    }

    /** Explicit user-initiated check from Settings / Update screen. Always runs live and reports back on the main thread. */
    static void checkNow(Context context,CheckCallback callback){
        final Context app=context.getApplicationContext();
        final Handler main=new Handler(Looper.getMainLooper());
        if(!CHECK_RUNNING.compareAndSet(false,true)){
            if(callback!=null)main.post(()->callback.onResult(cachedNewer(app),""));
            return;
        }
        Thread thread=new Thread(()->{
            try{
                FetchResult res=fetchManifest("");
                if(res==null||res.rawJson==null){
                    markFailed(app);
                    if(callback!=null)main.post(()->callback.onResult(cachedNewer(app),"Couldn’t reach update server."));
                    return;
                }
                ReleaseInfo parsed=parseManifest(res.rawJson);
                if(parsed==null){
                    markFailed(app);
                    if(callback!=null)main.post(()->callback.onResult(null,"Update manifest was invalid."));
                    return;
                }
                SharedPreferences.Editor edit=prefs(app).edit()
                    .putLong("last_ms",System.currentTimeMillis())
                    .remove("failed_ms")
                    .putString("manifest_json",res.rawJson);
                if(res.etag!=null&&!res.etag.isEmpty())edit.putString("etag",res.etag);
                edit.apply();
                ReleaseInfo newer=isNewer(parsed,BuildConfig.VERSION_CODE)?parsed:null;
                if(callback!=null)main.post(()->callback.onResult(newer,""));
            }catch(Exception e){
                markFailed(app);
                if(callback!=null)main.post(()->callback.onResult(cachedNewer(app),"Couldn’t check for updates. Check your connection."));
            }finally{
                CHECK_RUNNING.set(false);
            }
        },"grok-self-update-now");
        thread.setDaemon(true);
        thread.start();
    }

    /** Downloads, SHA-256 checks, and verifies package/signature match in background; reuses verified cache if present. */
    static void downloadAndVerify(Context context,ReleaseInfo info,DownloadCallback callback){
        final Context app=context.getApplicationContext();
        final Handler main=new Handler(Looper.getMainLooper());
        if(info==null||!isAllowedDownloadUrl(info.apkUrl)||!isValidSha256(info.sha256)){
            if(callback!=null)main.post(()->callback.onError("Invalid update metadata."));
            return;
        }
        if(!DOWNLOAD_RUNNING.compareAndSet(false,true)){
            if(callback!=null)main.post(()->callback.onError("Download already in progress."));
            return;
        }
        Thread thread=new Thread(()->{
            File part=null;
            try{
                File dir=new File(app.getCacheDir(),UPDATES_DIR);
                if(!dir.exists()&&!dir.mkdirs())throw new IOException("Could not prepare update folder.");
                String fileName=safeCacheFileName(info);
                File target=new File(dir,fileName);
                pruneOldFiles(dir,fileName);

                // Reuse already-verified APK (e.g. after returning from "Allow unknown apps" settings).
                if(target.isFile()&&verifyFileSha256(target,info.sha256)&&verifyApkMatchesInstalled(app,target,info.versionCode)){
                    if(callback!=null)main.post(()->callback.onReady(target));
                    return;
                }
                if(target.exists())target.delete();

                part=new File(dir,fileName+".part");
                if(part.exists())part.delete();

                Request req=new Request.Builder()
                    .url(info.apkUrl)
                    .get()
                    .header("User-Agent","GrokWear/"+BuildConfig.VERSION_NAME)
                    .build();

                try(Response response=http().newCall(req).execute()){
                    if(response.code()!=200||response.body()==null){
                        throw new IOException("Update download failed (HTTP "+response.code()+").");
                    }
                    ResponseBody body=response.body();
                    long total=body.contentLength()>0?body.contentLength():info.sizeBytes;
                    if(total>MAX_APK_BYTES)throw new IOException("Update package exceeds size limit.");

                    MessageDigest digest=MessageDigest.getInstance("SHA-256");
                    long downloaded=0,lastReported=0;
                    byte[] buf=new byte[16*1024];
                    try(InputStream in=body.byteStream();FileOutputStream out=new FileOutputStream(part)){
                        int n;
                        while((n=in.read(buf))!=-1){
                            downloaded+=n;
                            if(downloaded>MAX_APK_BYTES)throw new IOException("Update package exceeds size limit.");
                            digest.update(buf,0,n);
                            out.write(buf,0,n);
                            if(callback!=null&&(downloaded-lastReported>=32*1024||(total>0&&downloaded>=total))){
                                lastReported=downloaded;
                                final long d=downloaded,t=total;
                                main.post(()->callback.onProgress(d,t));
                            }
                        }
                        out.getFD().sync();
                    }

                    if(info.sizeBytes>0&&downloaded!=info.sizeBytes){
                        throw new IOException("Download size mismatch.");
                    }
                    String actualSha=toHex(digest.digest());
                    if(!MessageDigest.isEqual(actualSha.getBytes(StandardCharsets.UTF_8),info.sha256.getBytes(StandardCharsets.UTF_8))){
                        throw new IOException("Update integrity check (SHA-256) failed.");
                    }
                    if(!verifyApkMatchesInstalled(app,part,info.versionCode)){
                        throw new IOException("Update signature does not match this installed app.");
                    }
                    if(target.exists()&&!target.delete())throw new IOException("Could not replace previous update file.");
                    if(!part.renameTo(target))throw new IOException("Could not finalize verified update.");
                    part=null;
                    if(callback!=null)main.post(()->callback.onReady(target));
                }
            }catch(Exception e){
                if(part!=null&&part.exists())part.delete();
                String msg=e.getMessage();
                if(msg==null||msg.isEmpty())msg="Update download failed.";
                final String safe=msg;
                if(callback!=null)main.post(()->callback.onError(safe));
            }finally{
                DOWNLOAD_RUNNING.set(false);
            }
        },"grok-self-update-dl");
        thread.setDaemon(true);
        thread.start();
    }

    static boolean canRequestPackageInstalls(Context context){
        try{return context.getApplicationContext().getPackageManager().canRequestPackageInstalls();}
        catch(RuntimeException unavailable){return false;}
    }

    /** Launches the Wear OS installer for a verified APK, requesting unknown-app permission first if needed. */
    static InstallResult installApk(Activity activity,File apkFile,InstallStatusListener listener){
        if(activity==null||apkFile==null||!apkFile.isFile()){
            return new InstallResult(false,false,"Update file is missing.");
        }
        activeInstallListener=listener;
        Context app=activity.getApplicationContext();
        if(!canRequestPackageInstalls(app)){
            Intent perm=new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,Uri.parse("package:"+app.getPackageName()));
            if(perm.resolveActivity(app.getPackageManager())!=null){
                try{
                    activity.startActivity(perm);
                    return new InstallResult(false,true,"Allow installing updates for Grok Wear, then come back and tap Install.");
                }catch(ActivityNotFoundException|SecurityException ignored){}
            }
            // Some Wear OS builds omit the Settings screen; fall through to PackageInstaller if possible, else explain clearly.
            if(launchPackageInstallerSession(app,apkFile)){
                return new InstallResult(true,false,"Confirm the update prompt on your watch.");
            }
            return new InstallResult(false,true,"Enable Install unknown apps for Grok Wear in watch Settings, or install via ADB.");
        }

        // Primary path (mirrors Folio): ACTION_VIEW with FileProvider content URI.
        try{
            Uri uri=FileProvider.getUriForFile(activity,app.getPackageName()+".fileprovider",apkFile);
            Intent intent=new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri,"application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_ACTIVITY_NEW_TASK);
            if(intent.resolveActivity(app.getPackageManager())!=null){
                activity.startActivity(intent);
                return new InstallResult(true,false,"Confirm the update prompt on your watch.");
            }
        }catch(Exception ignored){}

        // Wear OS fallback when ACTION_VIEW isn't handled for APKs: PackageInstaller.Session.
        if(launchPackageInstallerSession(app,apkFile)){
            return new InstallResult(true,false,"Confirm the update prompt on your watch.");
        }
        return new InstallResult(false,false,"Watch has no package installer UI. Install via ADB or phone.");
    }

    private static boolean launchPackageInstallerSession(Context app,File apkFile){
        PackageInstaller.Session session=null;
        try{
            PackageInstaller installer=app.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params=new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(app.getPackageName());
            params.setSize(apkFile.length());
            int sessionId=installer.createSession(params);
            session=installer.openSession(sessionId);
            try(InputStream in=new FileInputStream(apkFile);OutputStream out=session.openWrite("base.apk",0,apkFile.length())){
                byte[] buf=new byte[16*1024];
                int n;
                while((n=in.read(buf))!=-1)out.write(buf,0,n);
                session.fsync(out);
            }
            Intent callbackIntent=new Intent(app,InstallReceiver.class).setAction(ACTION_INSTALL_RESULT);
            int flags=PendingIntent.FLAG_UPDATE_CURRENT|(Build.VERSION.SDK_INT>=31?PendingIntent.FLAG_MUTABLE:0);
            PendingIntent pending=PendingIntent.getBroadcast(app,sessionId,callbackIntent,flags);
            session.commit(pending.getIntentSender());
            session.close();
            session=null;
            return true;
        }catch(Exception failed){
            if(session!=null)try{session.abandon();}catch(Exception ignored){}
            return false;
        }
    }

    public static final class InstallReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context,Intent intent){
            if(intent==null||!ACTION_INSTALL_RESULT.equals(intent.getAction()))return;
            int status=intent.getIntExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_FAILURE);
            if(status==PackageInstaller.STATUS_PENDING_USER_ACTION){
                Intent confirm=parcelableIntent(intent,Intent.EXTRA_INTENT);
                if(confirm!=null){
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try{context.startActivity(confirm);return;}catch(Exception ignored){}
                }
                notifyInstall("Couldn’t open update confirmation.");
                return;
            }
            if(status==PackageInstaller.STATUS_SUCCESS){
                notifyInstall("Update installed.");
            }else if(status==PackageInstaller.STATUS_FAILURE_ABORTED){
                notifyInstall("Update cancelled.");
            }else if(status==PackageInstaller.STATUS_FAILURE_BLOCKED){
                notifyInstall("Install blocked. Allow unknown apps for Grok Wear.");
            }else if(status==PackageInstaller.STATUS_FAILURE_CONFLICT||status==PackageInstaller.STATUS_FAILURE_INCOMPATIBLE){
                notifyInstall("Update conflicts with installed signature.");
            }else if(status==PackageInstaller.STATUS_FAILURE_STORAGE){
                notifyInstall("Not enough watch storage for update.");
            }else{
                notifyInstall("Update could not be installed.");
            }
        }
    }

    private static void notifyInstall(String message){
        InstallStatusListener listener=activeInstallListener;
        if(listener!=null)new Handler(Looper.getMainLooper()).post(()->listener.onInstallMessage(message));
    }

    @SuppressWarnings("deprecation")
    private static Intent parcelableIntent(Intent intent,String key){
        if(Build.VERSION.SDK_INT>=33)return intent.getParcelableExtra(key,Intent.class);
        return intent.getParcelableExtra(key);
    }

    private static boolean verifyApkMatchesInstalled(Context app,File apkFile,int expectedVersionCode){
        try{
            PackageManager pm=app.getPackageManager();
            PackageInfo archive=archiveInfo(pm,apkFile.getAbsolutePath());
            if(archive==null)return false;
            if(!app.getPackageName().equals(archive.packageName))return false;
            long archiveCode=archive.getLongVersionCode();
            if(archiveCode!=expectedVersionCode)return false;
            PackageInfo installed=installedInfo(pm,app.getPackageName());
            if(installed==null)return false;
            if(archiveCode<installed.getLongVersionCode())return false;
            return certsIntersect(signingDigests(installed.signingInfo),signingDigests(archive.signingInfo));
        }catch(Exception failed){
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo archiveInfo(PackageManager pm,String path){
        if(Build.VERSION.SDK_INT>=33)return pm.getPackageArchiveInfo(path,PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        return pm.getPackageArchiveInfo(path,PackageManager.GET_SIGNING_CERTIFICATES);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo installedInfo(PackageManager pm,String pkg)throws PackageManager.NameNotFoundException {
        if(Build.VERSION.SDK_INT>=33)return pm.getPackageInfo(pkg,PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        return pm.getPackageInfo(pkg,PackageManager.GET_SIGNING_CERTIFICATES);
    }

    private static Set<String> signingDigests(SigningInfo info){
        if(info==null)return Collections.emptySet();
        Set<String> out=new HashSet<>();
        addSignatures(out,info.getApkContentsSigners());
        addSignatures(out,info.getSigningCertificateHistory());
        return out;
    }

    private static void addSignatures(Set<String> out,Signature[] sigs){
        if(sigs==null)return;
        for(Signature sig:sigs){
            if(sig==null)continue;
            try{
                out.add(toHex(MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())));
            }catch(Exception ignored){}
        }
    }

    private static boolean verifyFileSha256(File file,String expectedSha){
        if(!isValidSha256(expectedSha)||!file.isFile())return false;
        try(InputStream in=new FileInputStream(file)){
            MessageDigest md=MessageDigest.getInstance("SHA-256");
            byte[] buf=new byte[16*1024];
            int n;
            while((n=in.read(buf))!=-1)md.update(buf,0,n);
            String actual=toHex(md.digest());
            return MessageDigest.isEqual(actual.getBytes(StandardCharsets.UTF_8),expectedSha.getBytes(StandardCharsets.UTF_8));
        }catch(Exception failed){
            return false;
        }
    }

    private static void pruneOldFiles(File dir,String keepName){
        File[] files=dir.listFiles();
        if(files==null)return;
        for(File f:files){
            if(!f.getName().equals(keepName))f.delete();
        }
    }

    private static String toHex(byte[] bytes){
        char[] hex="0123456789abcdef".toCharArray();
        char[] out=new char[bytes.length*2];
        for(int i=0;i<bytes.length;i++){
            int b=bytes[i]&0xff;
            out[i*2]=hex[b>>>4];
            out[i*2+1]=hex[b&0x0f];
        }
        return new String(out);
    }

    private static void markFailed(Context app){
        try{prefs(app).edit().putLong("failed_ms",System.currentTimeMillis()).apply();}
        catch(RuntimeException ignored){}
    }

    private static OkHttpClient http(){
        synchronized(SelfUpdate.class){
            if(client==null){
                client=new OkHttpClient.Builder()
                    .connectTimeout(15,TimeUnit.SECONDS)
                    .readTimeout(30,TimeUnit.SECONDS)
                    .callTimeout(180,TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build();
            }
            return client;
        }
    }

    private static final class FetchResult {
        final String rawJson,etag;
        final boolean notModified;
        FetchResult(String rawJson,String etag,boolean notModified){
            this.rawJson=rawJson;this.etag=etag;this.notModified=notModified;
        }
    }

    private static FetchResult fetchManifest(String etag)throws Exception {
        Request.Builder rb=new Request.Builder()
            .url(MANIFEST_URL)
            .get()
            .header("Accept","application/json")
            .header("User-Agent","GrokWear/"+BuildConfig.VERSION_NAME);
        if(etag!=null&&!etag.isEmpty()&&etag.length()<=256&&!etag.contains("\n")&&!etag.contains("\r")){
            rb.header("If-None-Match",etag);
        }
        try(Response response=http().newCall(rb.build()).execute()){
            if(response.code()==304)return new FetchResult(null,etag,true);
            if(response.code()!=200||response.body()==null)return null;
            byte[] body=GrokVault.readBounded(response.body().byteStream(),(int)MAX_MANIFEST_BYTES);
            String raw=new String(body,StandardCharsets.UTF_8);
            if(parseManifest(raw)==null)return null;
            return new FetchResult(raw,response.header("ETag"),false);
        }
    }
}

package si.zya.grokwear;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import org.junit.Test;
import static org.junit.Assert.*;

public class SelfUpdateTest {
    private static final String VALID_SHA="0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test public void parsesValidManifest(){
        String json="{"
            +"\"versionCode\":63,"
            +"\"versionName\":\"0.9.1-pw\","
            +"\"apkUrl\":\"https://grokwear.dev-env.online/releases/GrokWear-v0.9.1-pw-b63.apk\","
            +"\"sha256\":\""+VALID_SHA.toUpperCase()+"\","
            +"\"sizeBytes\":2621440,"
            +"\"publishedAt\":\"2026-12-28T12:00:00Z\","
            +"\"changelog\":[\"Faster voice start\",\"Bug fixes\"]"
            +"}";
        SelfUpdate.ReleaseInfo info=SelfUpdate.parseManifest(json);
        assertNotNull(info);
        assertEquals(63,info.versionCode);
        assertEquals("0.9.1-pw",info.versionName);
        assertEquals(VALID_SHA,info.sha256);
        assertEquals(2621440L,info.sizeBytes);
        assertEquals(2,info.changelog.size());
        assertTrue(SelfUpdate.isNewer(info,62));
        assertFalse(SelfUpdate.isNewer(info,63));
        assertFalse(SelfUpdate.isNewer(info,64));
    }

    @Test public void rejectsInsecureOrWrongHostUrls(){
        assertTrue(SelfUpdate.isAllowedDownloadUrl("https://grokwear.dev-env.online/releases/GrokWear-v0.9.0-pw-b62.apk"));
        assertFalse("http rejected",SelfUpdate.isAllowedDownloadUrl("http://grokwear.dev-env.online/releases/app.apk"));
        assertFalse("other host rejected",SelfUpdate.isAllowedDownloadUrl("https://evil.example.com/releases/app.apk"));
        assertFalse("subdomain spoofing rejected",SelfUpdate.isAllowedDownloadUrl("https://grokwear.dev-env.online.evil.com/releases/app.apk"));
        assertFalse("userinfo rejected",SelfUpdate.isAllowedDownloadUrl("https://grokwear.dev-env.online@evil.com/releases/app.apk"));
        assertFalse("non-default port rejected",SelfUpdate.isAllowedDownloadUrl("https://grokwear.dev-env.online:8443/releases/app.apk"));
        assertFalse("wrong path rejected",SelfUpdate.isAllowedDownloadUrl("https://grokwear.dev-env.online/app.apk"));
        assertFalse("non-apk rejected",SelfUpdate.isAllowedDownloadUrl("https://grokwear.dev-env.online/releases/latest.json"));
        assertFalse("path traversal rejected",SelfUpdate.isAllowedDownloadUrl("https://grokwear.dev-env.online/releases/../secret.apk"));
        assertFalse("encoded traversal rejected",SelfUpdate.isAllowedDownloadUrl("https://grokwear.dev-env.online/releases/%2e%2e/secret.apk"));
        assertFalse("query string rejected",SelfUpdate.isAllowedDownloadUrl("https://grokwear.dev-env.online/releases/app.apk?x=1"));
    }

    @Test public void rejectsMalformedManifests(){
        assertNull(SelfUpdate.parseManifest(""));
        assertNull(SelfUpdate.parseManifest("not json"));
        // Missing sha256
        assertNull(SelfUpdate.parseManifest("{\"versionCode\":63,\"versionName\":\"0.9.1-pw\",\"apkUrl\":\"https://grokwear.dev-env.online/releases/a.apk\"}"));
        // Short sha256
        assertNull(SelfUpdate.parseManifest("{\"versionCode\":63,\"versionName\":\"0.9.1-pw\",\"apkUrl\":\"https://grokwear.dev-env.online/releases/a.apk\",\"sha256\":\"abcd\"}"));
        // Oversized APK
        assertNull(SelfUpdate.parseManifest("{\"versionCode\":63,\"versionName\":\"0.9.1-pw\",\"apkUrl\":\"https://grokwear.dev-env.online/releases/a.apk\",\"sha256\":\""+VALID_SHA+"\",\"sizeBytes\":999999999}"));
        // Zero versionCode
        assertNull(SelfUpdate.parseManifest("{\"versionCode\":0,\"versionName\":\"0.9.1-pw\",\"apkUrl\":\"https://grokwear.dev-env.online/releases/a.apk\",\"sha256\":\""+VALID_SHA+"\"}"));
    }

    @Test public void signingCertIntersectionAndSafeCacheNames(){
        assertTrue(SelfUpdate.certsIntersect(new HashSet<>(Arrays.asList("aa","bb")),new HashSet<>(Collections.singletonList("bb"))));
        assertFalse(SelfUpdate.certsIntersect(new HashSet<>(Collections.singletonList("aa")),new HashSet<>(Collections.singletonList("bb"))));
        assertFalse(SelfUpdate.certsIntersect(Collections.emptySet(),new HashSet<>(Collections.singletonList("aa"))));

        SelfUpdate.ReleaseInfo info=new SelfUpdate.ReleaseInfo(63,"0.9.1-pw/../../bad","https://grokwear.dev-env.online/releases/a.apk",VALID_SHA,1024,"",Collections.emptyList());
        String name=SelfUpdate.safeCacheFileName(info);
        assertFalse(name.contains("/"));
        assertTrue(name.endsWith("-b63.apk"));
    }
}

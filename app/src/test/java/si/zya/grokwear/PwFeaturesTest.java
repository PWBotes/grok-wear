package si.zya.grokwear;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class PwFeaturesTest {
    private static byte[] tone(int amplitude,int samples){
        byte[] b=new byte[samples*2];
        for(int i=0;i<samples;i++){
            int v=(int)Math.round(amplitude*Math.sin(i*2*Math.PI*440/24000));
            b[2*i]=(byte)v;b[2*i+1]=(byte)(v>>8);
        }
        return b;
    }

    @Test public void identicalTextDoesNotMatchAnotherNonce()throws Exception {
        JSONObject first=new JSONObject().put("role","user").put("clientNonce","first").put("text","OK").put("atMs",5000);
        JSONArray entries=new JSONArray().put(first).put(new JSONObject().put("role","assistant"));
        assertFalse(ChatSync.found(entries,"second","OK",5001,true));
        assertTrue(ChatSync.found(entries,"first","OK",5000,true));
        first.remove("clientNonce");
        assertTrue(ChatSync.found(entries,"first","OK",5000,true));
        assertFalse(ChatSync.found(entries,"first","OK",500000,true));
    }

    @Test public void partialUpdatesPreserveNameAndAvatarWhileClearingTransientKeys()throws Exception {
        JSONObject b=new JSONObject()
            .put("name","Bot")
            .put("avatarShape","orb")
            .put("avatarColor","blue")
            .put("awaiting",true)
            .put("hiddenFromSidebar",true);
        assertTrue(ChatSync.mergeBotRow(b,new JSONObject().put("name","").put("unreadCount",2)));
        assertEquals("Bot",b.getString("name"));
        assertEquals("orb",b.getString("avatarShape"));
        assertEquals("blue",b.getString("avatarColor"));
        assertEquals(2,b.getInt("unreadCount"));
        assertFalse(b.has("awaiting"));
        assertFalse(b.has("hiddenFromSidebar"));
        // Setting hiddenFromSidebar to true is detected as a visible change.
        assertTrue(ChatSync.mergeBotRow(b,new JSONObject().put("unreadCount",2).put("hiddenFromSidebar",true)));
        assertTrue(b.getBoolean("hiddenFromSidebar"));
    }

    @Test public void micGainModesBehaveCorrectly(){
        // Default AUTO matches upstream PREAMP/MAX_GAIN.
        MicGain auto=new MicGain();
        assertEquals(MicGain.PREAMP,auto.gain(),0.0001);

        // OFF passes PCM through unmodified at 1x gain.
        MicGain off=new MicGain(MicGain.OFF);
        assertEquals(1.0,off.gain(),0.0001);
        byte[] sample=tone(300,1024);
        byte[] copy=sample.clone();
        off.process(sample,sample.length,true);
        assertArrayEquals(copy,sample);
        assertEquals(1.0,off.gain(),0.0001);

        // HIGH starts at 8x and can climb above AUTO's 12x cap on quiet speech between quiet pauses.
        MicGain high=new MicGain(MicGain.HIGH);
        assertEquals(8.0,high.gain(),0.0001);
        for(int burst=0;burst<6;burst++){
            high.process(tone(10,1024),2048,true);
            for(int i=0;i<20;i++)high.process(tone(200,1024),2048,true);
        }
        assertTrue("high gain "+high.gain(),high.gain()>MicGain.MAX_GAIN&&high.gain()<=20.0001);
    }

    @Test public void voiceBoostSettingsAndSoftwareFallbackWork(){
        assertEquals(0,MicSource.voiceBoostMb(MicSource.VOICE_NORMAL));
        assertEquals(NativeAudio.VOICE_BOOST_MB,MicSource.voiceBoostMb(MicSource.VOICE_LOUD));
        assertEquals(1500,MicSource.voiceBoostMb(MicSource.VOICE_MAX));
        assertEquals(NativeAudio.VOICE_BOOST_MB,MicSource.voiceBoostMb(99));

        assertTrue(NativeAudio.shouldBoostVoice(true,1000));
        assertFalse(NativeAudio.shouldBoostVoice(false,1000));
        assertFalse(NativeAudio.shouldBoostVoice(true,0));

        byte[] quiet=tone(2000,256);
        int before=MicSource.peak(quiet,quiet.length);
        NativeAudio.boostPcm(quiet,0,quiet.length,3.16);
        int after=MicSource.peak(quiet,quiet.length);
        assertTrue("boosted peak "+after+" vs "+before,after>before*2&&after<=32767);
    }

    @Test public void echoGateRespectsVoiceInterrupt(){
        assertTrue(NativeAudio.suppressEcho(false,true,true,false,0));
        assertTrue(NativeAudio.suppressEcho(false,true,true,false,MicSource.ECHO_TAIL_MS-1));
        assertFalse(NativeAudio.suppressEcho(false,true,true,false,MicSource.ECHO_TAIL_MS));
        assertFalse("voice interrupt disables raw echo gate",NativeAudio.suppressEcho(true,true,true,false,0));
        assertFalse("headset never gates",NativeAudio.suppressEcho(false,true,false,false,0));
        assertFalse("silent replies never gate",NativeAudio.suppressEcho(false,true,true,true,0));
        assertFalse("call mic never gates",NativeAudio.suppressEcho(false,false,true,false,0));
    }

    @Test public void upstreamVersionsIgnorePwSuffix(){
        assertEquals("",UpdateCheck.newer("v0.9.0","0.9.0-pw"));
        assertEquals("0.9.1",UpdateCheck.newer("v0.9.1","0.9.0-pw"));
    }
}

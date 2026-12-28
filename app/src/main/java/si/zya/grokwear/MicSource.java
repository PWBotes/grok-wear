package si.zya.grokwear;

import android.content.Context;
import android.media.MediaRecorder;

/**
 * Settings → Microphone: which source a call records from.
 * - Call audio (the default, as before): Android's call source, with echo cancelling, so you can talk over the Bot.
 * - Voice recognition or Plain mic: for watches whose call source is far too quiet (an OPPO Watch X, a OnePlus Watch 3).
 *   They record raw, so NativeAudio boosts them when quiet (MicGain) and, with no echo cancelling, mutes them while
 *   the Bot speaks on the watch speaker. Tap the Bot's face to interrupt it instead.
 * A raw source that won't open, or that hears digital silence, falls back to call audio for the rest of the call.
 *
 * Adapted from PWBotes' OPPO Watch X build (github.com/PWBotes/grok-wear).
 */
final class MicSource {
    private MicSource(){}
    static final int CALL=0,RECOGNITION=1,PLAIN=2;
    static final int VOICE_NORMAL=0,VOICE_LOUD=1,VOICE_MAX=2;
    private static final String PREFS="grokwear_ui",KEY="mic_source",
        KEY_BOOST="mic_boost",KEY_VOICE_BOOST="voice_boost",KEY_VOICE_INTERRUPT="voice_interrupt",KEY_KEEP_SCREEN="keep_screen_on";

    static int get(Context context){
        try{return valid(context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).getInt(KEY,CALL));}
        catch(RuntimeException unavailable){return CALL;}
    }
    static void set(Context context,int value){
        try{context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putInt(KEY,valid(value)).apply();}
        catch(RuntimeException ignored){}
    }
    static int valid(int value){return value==RECOGNITION||value==PLAIN?value:CALL;}

    /** Raw mic digital gain mode (MicGain.AUTO default, OFF, HIGH). */
    static int boost(Context context){
        try{return MicGain.validMode(context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).getInt(KEY_BOOST,MicGain.AUTO));}
        catch(RuntimeException unavailable){return MicGain.AUTO;}
    }
    static void setBoost(Context context,int value){
        try{context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putInt(KEY_BOOST,MicGain.validMode(value)).apply();}
        catch(RuntimeException ignored){}
    }
    static int nextBoost(int value){
        int current=MicGain.validMode(value);
        return current==MicGain.AUTO?MicGain.HIGH:current==MicGain.HIGH?MicGain.OFF:MicGain.AUTO;
    }

    /** Watch speaker voice loudness boost: Loud (+10 dB, official default), Max (+15 dB), or Normal (0 dB). */
    static int voiceBoost(Context context){
        try{return validVoiceBoost(context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).getInt(KEY_VOICE_BOOST,VOICE_LOUD));}
        catch(RuntimeException unavailable){return VOICE_LOUD;}
    }
    static void setVoiceBoost(Context context,int value){
        try{context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putInt(KEY_VOICE_BOOST,validVoiceBoost(value)).apply();}
        catch(RuntimeException ignored){}
    }
    static int validVoiceBoost(int value){return value==VOICE_NORMAL||value==VOICE_MAX?value:VOICE_LOUD;}
    static int nextVoiceBoost(int value){
        int current=validVoiceBoost(value);
        return current==VOICE_LOUD?VOICE_MAX:current==VOICE_MAX?VOICE_NORMAL:VOICE_LOUD;
    }
    static int voiceBoostMb(int setting){
        switch(validVoiceBoost(setting)){
            case VOICE_NORMAL:return 0;
            case VOICE_MAX:return 1500;
            default:return NativeAudio.VOICE_BOOST_MB;
        }
    }

    /** Allow talking over the Bot even with a raw microphone (disables the speaker echo gate; off by default). */
    static boolean voiceInterrupt(Context context){
        try{return context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).getBoolean(KEY_VOICE_INTERRUPT,false);}
        catch(RuntimeException unavailable){return false;}
    }
    static void setVoiceInterrupt(Context context,boolean on){
        try{context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putBoolean(KEY_VOICE_INTERRUPT,on).apply();}
        catch(RuntimeException ignored){}
    }

    /** Keep full bright screen on during calls instead of Ambient Mode (off by default, preserving AmbientCall). */
    static boolean keepScreenOn(Context context){
        try{return context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).getBoolean(KEY_KEEP_SCREEN,false);}
        catch(RuntimeException unavailable){return false;}
    }
    static void setKeepScreenOn(Context context,boolean on){
        try{context.getApplicationContext().getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putBoolean(KEY_KEEP_SCREEN,on).apply();}
        catch(RuntimeException ignored){}
    }

    /** The sources to try, in order: the chosen one, then call audio if it isn't that already. */
    static int[] order(int setting){
        switch(valid(setting)){
            case RECOGNITION:return new int[]{MediaRecorder.AudioSource.VOICE_RECOGNITION,MediaRecorder.AudioSource.VOICE_COMMUNICATION};
            case PLAIN:return new int[]{MediaRecorder.AudioSource.MIC,MediaRecorder.AudioSource.VOICE_COMMUNICATION};
            default:return new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION};
        }
    }
    /** Raw sources get no echo cancelling from the platform, so the app boosts and gates them itself. */
    static boolean raw(int source){return source!=MediaRecorder.AudioSource.VOICE_COMMUNICATION;}
    /** A short name for logs and Report a problem. */
    static String name(int source){
        switch(source){
            case MediaRecorder.AudioSource.VOICE_COMMUNICATION:return "call";
            case MediaRecorder.AudioSource.VOICE_RECOGNITION:return "recognition";
            case MediaRecorder.AudioSource.MIC:return "plain";
            default:return "source_"+source;
        }
    }
    /** How long after the Bot's voice stops a raw mic stays muted, so the speaker's tail isn't heard as the caller. */
    static final long ECHO_TAIL_MS=400;
    /** Whether a raw mic's frame is replaced with silence: the Bot is audible on the watch speaker, or just was. */
    static boolean echoGate(boolean raw,boolean speaker,boolean silent,long sinceVoiceMs){
        return raw&&speaker&&!silent&&sinceVoiceMs<ECHO_TAIL_MS;
    }

    /** Peak sample magnitude of 16-bit little-endian PCM. */
    static int peak(byte[] pcm,int length){int max=0;
        for(int i=0;i+1<length;i+=2){int s=Math.abs((int)(short)((pcm[i]&255)|(pcm[i+1]<<8)));if(s>max)max=s;}
        return max;
    }
    /** Audio whose peak never rose above this is digital silence: a real microphone always has a noise floor. */
    static final int SILENT_PEAK=4;
    /** About 1.5 s of 24 kHz 16-bit mono is heard before a raw source is judged silent. */
    static final long PROBE_BYTES=24000L*2*3/2;
}

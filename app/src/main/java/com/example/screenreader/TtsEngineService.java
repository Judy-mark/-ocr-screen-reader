package com.example.screenreader;

import android.media.AudioFormat;
import android.speech.tts.*;
import com.k2fsa.sherpa.onnx.GeneratedAudio;

/** Makes the built-in voice selectable under Android's "Preferred engine". */
public final class TtsEngineService extends TextToSpeechService {
    private volatile boolean stopped;

    @Override protected int onIsLanguageAvailable(String lang, String country, String variant) {
        // English is accepted too, so phones set to English do not go silent
        if (!(lang.equals("fil") || lang.equals("tgl") || lang.equals("tl") || lang.equals("eng")))
            return TextToSpeech.LANG_NOT_SUPPORTED;
        return SherpaVoice.isDownloaded(this) ? TextToSpeech.LANG_AVAILABLE : TextToSpeech.LANG_MISSING_DATA;
    }

    @Override protected String[] onGetLanguage() { return new String[] {"fil", "PHL", ""}; }

    @Override protected int onLoadLanguage(String lang, String country, String variant) {
        return onIsLanguageAvailable(lang, country, variant);
    }

    @Override protected void onStop() { stopped = true; }

    @Override protected void onSynthesizeText(SynthesisRequest request, SynthesisCallback callback) {
        stopped = false;
        if (!SherpaVoice.isDownloaded(this)) { callback.error(); return; }
        try {
            float speed = Math.max(0.5f, Math.min(3f, request.getSpeechRate() / 100f));
            boolean started = false;
            for (String part : request.getCharSequenceText().toString().split("(?<=[.!?\\n])\\s*")) {
                if (stopped) return;
                if (part.trim().isEmpty()) continue;
                GeneratedAudio a = SherpaVoice.generate(this, part, speed);
                if (!started) { callback.start(a.getSampleRate(), AudioFormat.ENCODING_PCM_16BIT, 1); started = true; }
                float[] s = a.getSamples();
                byte[] out = new byte[s.length * 2];
                for (int i = 0; i < s.length; i++) {
                    int v = (int) (Math.max(-1f, Math.min(1f, s[i])) * 32767);
                    out[2 * i] = (byte) v;
                    out[2 * i + 1] = (byte) (v >> 8);
                }
                int max = callback.getMaxBufferSize();
                for (int at = 0; at < out.length && !stopped; at += max)
                    callback.audioAvailable(out, at, Math.min(max, out.length - at));
            }
            if (!started) callback.start(16000, AudioFormat.ENCODING_PCM_16BIT, 1);
            callback.done();
        } catch (Throwable e) {
            callback.error();
        }
    }
}

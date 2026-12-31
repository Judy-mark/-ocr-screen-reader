package com.example.screenreader;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import java.util.ArrayList;
import java.util.Arrays;

/** Android asks an engine which voices it has. */
public final class CheckVoiceData extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        boolean ok = SherpaVoice.isDownloaded(this);
        ArrayList<String> voices = new ArrayList<>(Arrays.asList("fil-PHL", "eng-USA"));
        Intent result = new Intent();
        result.putStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, ok ? voices : new ArrayList<String>());
        result.putStringArrayListExtra(TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES, ok ? new ArrayList<String>() : voices);
        setResult(ok ? TextToSpeech.Engine.CHECK_VOICE_DATA_PASS : TextToSpeech.Engine.CHECK_VOICE_DATA_FAIL, result);
        finish();
    }
}

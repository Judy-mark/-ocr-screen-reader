package com.example.screenreader;

import android.content.Context;
import android.media.*;
import com.k2fsa.sherpa.onnx.*;
import java.io.File;
import java.util.concurrent.*;

/** Built-in offline Tagalog voice (MMS, non-commercial licence). Java, so the Kotlin version of the library does not matter. */
public final class SherpaVoice {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile int ticket = 0;
    private volatile boolean speaking = false;
    /** id, name, download size in MB */
    static final String[][] VOICES = {
        {"tgl", "🇵🇭 Tagalog • MMS", "115"},
        {"amy", "🇺🇸 English (US) • Amy, female", "64"},
        {"ryan", "🇺🇸 English (US) • Ryan, male", "64"},
        {"en_US-lessac-low", "🇺🇸 English (US) • Lessac, female", "64"},
        {"en_US-kathleen-low", "🇺🇸 English (US) • Kathleen, female", "64"},
        {"en_GB-alan-low", "🇬🇧 English (UK) • Alan, male", "64"},
        {"en_GB-southern_english_female-low", "🇬🇧 English (UK) • Southern, female", "64"},
        {"es_ES-davefx-medium", "🇪🇸 Spanish • DaveFX", "64"},
        {"es_MX-ald-medium", "🇲🇽 Spanish • Ald", "64"},
        {"fr_FR-siwis-low", "🇫🇷 French • Siwis", "26"},
        {"de_DE-thorsten-low", "🇩🇪 German • Thorsten", "64"},
        {"it_IT-riccardo-x_low", "🇮🇹 Italian • Riccardo", "26"},
        {"pt_BR-faber-medium", "🇧🇷 Portuguese • Faber", "64"},
        {"ru_RU-irina-medium", "🇷🇺 Russian • Irina", "64"},
        {"ar_JO-kareem-medium", "🇯🇴 Arabic • Kareem", "64"},
        {"zh_CN-huayan-medium", "🇨🇳 Chinese • Huayan", "64"},
        {"vi_VN-vais1000-medium", "🇻🇳 Vietnamese • VAIS", "64"},
        {"id_ID-news_tts-medium", "🇮🇩 Indonesian • News", "64"},
        {"hi_IN-pratham-medium", "🇮🇳 Hindi • Pratham", "64"},
        {"pl_PL-gosia-medium", "🇵🇱 Polish • Gosia", "64"},
        {"tr_TR-dfki-medium", "🇹🇷 Turkish • DFKI", "64"},
        {"uk_UA-lada-x_low", "🇺🇦 Ukrainian • Lada", "26"},
        {"sv_SE-nst-medium", "🇸🇪 Swedish • NST", "64"},
    };

    /** Name of the Piper package ("amy" and "ryan" are short ids kept from older versions) */
    static String piper(String voice) {
        return voice.equals("amy") || voice.equals("ryan") ? "en_US-" + voice + "-low" : voice;
    }

    /** "tgl" (Tagalog), "amy" (English, female) or "ryan" (English, male) */
    public static String current(Context c) {
        return c.getSharedPreferences("sr", Context.MODE_PRIVATE).getString("builtin_voice", "tgl");
    }

    public static File dir(Context c, String voice) { return new File(c.getFilesDir(), "voice-" + voice); }

    public static File model(Context c, String voice) {
        return new File(dir(c, voice), voice.equals("tgl") ? "model.onnx" : piper(voice) + ".onnx");
    }

    public static boolean isDownloaded(Context c, String voice) {
        // English voices are unpacked from an archive: "ready" is written only when all files are there
        return model(c, voice).exists() && new File(dir(c, voice), "tokens.txt").exists()
            && (voice.equals("tgl") || new File(dir(c, voice), "ready").exists());
    }

    public static boolean isDownloaded(Context c) { return isDownloaded(c, current(c)); }

    // Tagalog names for common emoji, English for the English voices
    private static final String[][] EMOJI = {
        {"😂", "tumatawa nang naiiyak", "crying laughing"}, {"🤣", "halakhak", "rolling laughing"},
        {"😭", "umiiyak", "loudly crying"}, {"😢", "malungkot", "crying"}, {"😊", "nakangiti", "smiling"},
        {"😁", "nakangisi", "grinning"}, {"😅", "natatawang pinagpapawisan", "sweat smile"},
        {"😍", "pusong mata", "heart eyes"}, {"🥰", "kinikilig", "smiling with hearts"}, {"😘", "halik", "kiss"},
        {"😡", "galit", "angry"}, {"😱", "gulat na gulat", "screaming"}, {"🤔", "nag-iisip", "thinking"},
        {"😴", "tulog", "sleeping"}, {"😎", "astig", "cool"}, {"🙄", "irap", "eye roll"},
        {"❤", "puso", "heart"}, {"💔", "pusong sawi", "broken heart"}, {"👍", "ayos", "thumbs up"},
        {"👎", "ayaw", "thumbs down"}, {"🙏", "salamat po", "folded hands"}, {"👏", "palakpak", "clap"},
        {"🔥", "apoy", "fire"}, {"🎉", "selebrasyon", "party"}, {"🎄", "christmas tree", "christmas tree"},
        {"🎤", "mikropono", "microphone"}, {"😆", "tawang tawa", "laughing"}, {"😉", "kindat", "wink"},
    };

    static String sayEmoji(String text, boolean tagalog) {
        for (String[] e : EMOJI) text = text.replace(e[0], " " + e[tagalog ? 1 : 2] + " ");
        return text;
    }

    private static OfflineTts tts;
    private static String loaded;

    static synchronized GeneratedAudio generate(Context c, String text, float speed) {
        String voice = current(c);
        if (tts == null || !voice.equals(loaded)) {
            if (tts != null) tts.release();
            tts = null;
            load(c, voice);
        }
        boolean english = voice.equals("amy") || voice.equals("ryan") || voice.startsWith("en_");
        if (voice.equals("tgl") || english) text = sayEmoji(text, voice.equals("tgl"));
        return tts.generate(text, 0, speed);
    }

    public boolean isSpeaking() { return speaking; }

    public void stop() { ticket++; speaking = false; }

    /** fallback runs if the voice cannot be loaded or used */
    public void speak(Context c, String text, float speed, Runnable fallback) {
        final int mine = ++ticket;
        speaking = true;
        worker.execute(() -> {
            try {
                if (mine != ticket) return;
                for (String part : text.split("(?<=[.!?\\n])\\s*")) {   // first words come out sooner
                    if (mine != ticket) return;
                    if (part.trim().isEmpty()) continue;
                    GeneratedAudio a = generate(c, part, speed);
                    play(a.getSamples(), a.getSampleRate(), mine);
                }
            } catch (Throwable e) {
                if (mine == ticket) fallback.run();
            } finally {
                if (mine == ticket) speaking = false;
            }
        });
    }

    private static void load(Context c, String voice) {
        File d = dir(c, voice);
        OfflineTtsVitsModelConfig vits = new OfflineTtsVitsModelConfig();
        vits.setModel(model(c, voice).getAbsolutePath());
        vits.setTokens(new File(d, "tokens.txt").getAbsolutePath());
        if (!voice.equals("tgl")) vits.setDataDir(new File(d, "espeak-ng-data").getAbsolutePath());
        OfflineTtsModelConfig config = new OfflineTtsModelConfig();
        config.setVits(vits);
        config.setNumThreads(2);
        OfflineTtsConfig all = new OfflineTtsConfig();
        all.setModel(config);
        tts = new OfflineTts(null, all);
        loaded = voice;
    }

    private void play(float[] s, int rate, int mine) throws InterruptedException {
        if (s.length == 0) return;
        AudioTrack t = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(s.length * 4)
            .build();
        try {
            t.write(s, 0, s.length, AudioTrack.WRITE_BLOCKING);
            t.play();
            while (mine == ticket && t.getPlaybackHeadPosition() < s.length) Thread.sleep(20);
        } finally {
            t.release();
        }
    }
}

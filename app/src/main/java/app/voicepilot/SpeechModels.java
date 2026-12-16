package app.voicepilot;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.function.IntConsumer;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;

/**
 * Downloads the free speech models once (about 210 MB, from the sherpa-onnx GitHub releases)
 * and keeps only what is used: Silero voice detection and the int8 Whisper "base" model (about 150 MB).
 */
class SpeechModels {
    private static final String BASE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/";

    final File vad, encoder, decoder, tokens;

    private SpeechModels(File dir) {
        vad = new File(dir, "silero_vad.onnx");
        encoder = new File(dir, "base-encoder.int8.onnx");
        decoder = new File(dir, "base-decoder.int8.onnx");
        tokens = new File(dir, "base-tokens.txt");
    }

    /** Blocking; call off the main thread. percent reports download progress 0-100. */
    static SpeechModels get(File filesDir, IntConsumer percent) throws IOException {
        File dir = new File(filesDir, "speech");
        SpeechModels m = new SpeechModels(dir);
        File done = new File(dir, ".done");
        if (done.exists()) return m;
        dir.mkdirs();

        try (InputStream in = open(BASE + "silero_vad.onnx", null)) {
            Files.copy(in, m.vad.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        extract(BASE + "sherpa-onnx-whisper-base.tar.bz2", percent, m.encoder, m.decoder, m.tokens);
        done.createNewFile();
        return m;
    }

    /** Streams a .tar.bz2 and writes out only the wanted files (matched by name), skipping everything else. */
    private static void extract(String url, IntConsumer percent, File... wanted) throws IOException {
        try (InputStream in = open(url, percent);
             TarArchiveInputStream tar = new TarArchiveInputStream(new BZip2CompressorInputStream(new BufferedInputStream(in)))) {
            byte[] buf = new byte[256 * 1024];
            for (TarArchiveEntry e; (e = tar.getNextTarEntry()) != null; ) {
                String name = new File(e.getName()).getName();
                File out = null;
                for (File w : wanted) if (w.getName().equals(name)) out = w;
                if (out == null) continue;
                try (FileOutputStream f = new FileOutputStream(out)) {
                    for (int n; (n = tar.read(buf)) > 0; ) f.write(buf, 0, n);
                }
            }
        }
        for (File w : wanted) if (!w.exists()) throw new IOException("model download was incomplete");
    }

    private static InputStream open(String url, IntConsumer percent) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(true);
        InputStream in = conn.getInputStream();
        long total = conn.getContentLengthLong();
        if (percent == null || total <= 0) return in;
        return new java.io.FilterInputStream(in) {
            long read; int last = -1;
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0) {
                    read += n;
                    int p = (int) (read * 100 / total);
                    if (p != last) { last = p; percent.accept(p); }
                }
                return n;
            }
        };
    }
}

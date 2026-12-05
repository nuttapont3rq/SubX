package com.subx.subtitletool;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 极简 SRT 读 / 写实现。
 * 支持：编号行（可缺省）、时间轴 00:00:01,000 --> 00:00:04,000、多行正文、BOM、CRLF。
 */
public final class SrtFile {

    public static final class Cue {
        public int index;
        public long startMs;
        public long endMs;
        public String text;      // 原文（\n 分隔多行）
        public String translation; // 译文，可空

        public Cue(int index, long startMs, long endMs, String text) {
            this.index = index;
            this.startMs = startMs;
            this.endMs = endMs;
            this.text = text;
        }
    }

    private static final Pattern TIME_LINE = Pattern.compile(
            "(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})");

    private SrtFile() {
    }

    public static List<Cue> parse(InputStream in) throws Exception {
        List<Cue> cues = new ArrayList<>();
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        long pendingStart = -1, pendingEnd = -1;
        StringBuilder body = new StringBuilder();
        int autoIndex = 0;
        boolean firstLine = true;

        while ((line = br.readLine()) != null) {
            if (firstLine) {
                firstLine = false;
                if (line.length() > 0 && line.charAt(0) == '\uFEFF') {
                    line = line.substring(1);
                }
            }
            Matcher m = TIME_LINE.matcher(line);
            if (m.find()) {
                if (pendingStart >= 0) {
                    cues.add(new Cue(++autoIndex, pendingStart, pendingEnd, trim(body.toString())));
                    body.setLength(0);
                }
                pendingStart = toMs(m.group(1), m.group(2), m.group(3), m.group(4));
                pendingEnd = toMs(m.group(5), m.group(6), m.group(7), m.group(8));
            } else if (line.trim().isEmpty()) {
                if (pendingStart >= 0) {
                    cues.add(new Cue(++autoIndex, pendingStart, pendingEnd, trim(body.toString())));
                    body.setLength(0);
                    pendingStart = pendingEnd = -1;
                }
            } else {
                if (pendingStart >= 0) {           // 只在时间轴之后的正文才收集
                    if (body.length() > 0) body.append('\n');
                    body.append(line);
                }
            }
        }
        if (pendingStart >= 0) {
            cues.add(new Cue(++autoIndex, pendingStart, pendingEnd, trim(body.toString())));
        }
        br.close();
        return cues;
    }

    public static List<Cue> parse(File f) throws Exception {
        java.io.FileInputStream fis = new java.io.FileInputStream(f);
        try {
            return parse(fis);
        } finally {
            fis.close();
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static long toMs(String h, String m, String s, String ms) {
        long v = Long.parseLong(h) * 3600000L + Long.parseLong(m) * 60000L + Long.parseLong(s) * 1000L;
        String mm = ms;
        while (mm.length() < 3) mm = mm + "0";
        return v + Long.parseLong(mm.substring(0, 3));
    }

    public static String format(long ms) {
        if (ms < 0) ms = 0;
        long h = ms / 3600000L;
        long m = (ms % 3600000L) / 60000L;
        long s = (ms % 60000L) / 1000L;
        long r = ms % 1000L;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, r);
    }

    /** mode: 0=仅原文 1=仅译文 2=双语（译文在上，原文在下） */
    public static void write(List<Cue> cues, File out, int mode) throws Exception {
        File parent = out.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        FileOutputStream fos = new FileOutputStream(out);
        Writer w = new OutputStreamWriter(fos, StandardCharsets.UTF_8);
        int n = 0;
        for (Cue c : cues) {
            String original = c.text == null ? "" : c.text.trim();
            String translated = c.translation == null ? "" : c.translation.trim();
            String body;
            if (mode == 1) {
                body = translated.isEmpty() ? original : translated;
            } else if (mode == 2) {
                if (translated.isEmpty()) body = original;
                else if (original.isEmpty()) body = translated;
                else body = translated + "\n" + original;
            } else {
                body = original;
            }
            if (body.trim().isEmpty()) continue;
            w.write(String.valueOf(++n));
            w.write("\n");
            w.write(format(c.startMs));
            w.write(" --> ");
            w.write(format(c.endMs));
            w.write("\n");
            w.write(body);
            w.write("\n\n");
        }
        w.flush();
        w.close();
        fos.close();
    }
}

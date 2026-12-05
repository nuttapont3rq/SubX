package com.subx.subtitletool;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Single activity: model management + file picking + job execution + export.
 * No video player. Long jobs run on a worker thread; UI only receives state updates.
 */
public class MainActivity extends AppCompatActivity {

    /** SenseVoice language codes accepted by sherpa-onnx. */
    private static final String[] SRC_CODES = {"auto", "zh", "en", "ja", "ko", "yue"};
    private static final int[] SRC_LABELS = {
            R.string.lang_auto, R.string.lang_zh, R.string.lang_en,
            R.string.lang_ja, R.string.lang_ko, R.string.lang_yue
    };

    /** Translation targets. ML Kit supports all of these; Thai is the default. */
    private static final String[] TGT_CODES = {"th", "en", "zh", "ja", "ko"};
    private static final int[] TGT_LABELS = {
            R.string.lang_th, R.string.lang_en, R.string.lang_zh,
            R.string.lang_ja, R.string.lang_ko
    };

    private static final int[] STYLE_LABELS = {
            R.string.style_formal, R.string.style_natural, R.string.style_adult
    };

    /** In-app language switch. "" = follow system. */
    private static final String[][] UI_LANGS = {
            {"", "English"},
            {"th", "ไทย"},
            {"zh", "中文"}
    };

    private static final int ID_MENU_QWEN = 1001;
    private static final int ID_MENU_LANG_BASE = 1010;

    private TextView tvModelState, tvModelPath, tvPicked, tvStage, tvLog;
    private Button btnStart, btnExport, btnCancel, btnPickMedia, btnPickSrt,
            btnDownloadModel, btnImportModel;
    private ProgressBar progress;
    private Spinner spSource, spTarget, spStyle;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder logBuf = new StringBuilder();

    private ModelManager mm;
    private Prefs prefs;
    private Uri pickedMedia, pickedSrt;
    private List<SrtFile.Cue> cues = new ArrayList<>();
    private volatile boolean cancelled, running;
    private int pendingAction; // 1=media 2=srt 3=model

    // ---------------- 无 GUI 输入通道（自动化 / 调试） ----------------
    /** --es subx_infile &lt;绝对路径 或 content:// URI&gt; */
    public static final String EXTRA_INFILE = "subx_infile";
    /** --ez subx_autostart true → 拿到文件后立刻 startJob() */
    public static final String EXTRA_AUTOSTART = "subx_autostart";
    /** --es subx_mode media|srt → 按媒体还是按字幕解析（默认 media） */
    public static final String EXTRA_MODE = "subx_mode";

    /** 日志节流：避免 tvLog.setText 在长任务里把主线程打爆。 */
    private long lastLogPushAt = 0L;
    private final Runnable logPusher = this::pushLogNow;

    /** 最近一次写出的双语 SRT 文件名；必须声明在 createDoc 之前，否则 lambda 里属于非法前向引用 */
    private String lastExportName = "subtitle.srt";
    /** 本次导出所选格式：0=原文 1=译文 2=双语 */
    private int lastExportMode = 2;


    /** tvStage 去重：文本没变就不 setText。长任务里 progress 会高频回调，
     *  每次都走一遍 TextView 的 span 处理会把主线程堆打爆（历史 OOM 就是这条路）。 */
    private String lastStage = null;

    private final ActivityResultLauncher<String[]> pickDoc = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) { pendingAction = 0; return; }
                try {
                    getContentResolver().takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored) { }
                int act = pendingAction;
                pendingAction = 0;
                if (act == 1) {
                    pickedMedia = uri;
                    pickedSrt = null;
                    tvPicked.setText(getString(R.string.picked_media, nameOf(uri)));
                    log(getString(R.string.picked_media, uri.toString()));
                } else if (act == 2) {
                    pickedSrt = uri;
                    pickedMedia = null;
                    tvPicked.setText(getString(R.string.picked_srt, nameOf(uri)));
                    log(getString(R.string.picked_srt, uri.toString()));
                } else if (act == 3) {
                    importModelFile(uri);
                }
            });

    private final ActivityResultLauncher<String> createDoc = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/x-subrip"), uri -> {
                if (uri == null) { log(getString(R.string.log_export_cancelled)); return; }
                try {
                    File src = new File(new File(mm.dir(), "output"), lastExportName);
                    if (!src.exists()) {
                        // 选择的目标文件尚未生成时（例如只跑过原文），就地按所选格式补写一份
                        SrtFile.write(cues, src, lastExportMode);
                    }
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    FileInputStream fis = new FileInputStream(src);
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                    fis.close();
                    os.flush();
                    os.close();
                    log(getString(R.string.log_exported, uri.toString()));
                } catch (Exception e) {
                    log(getString(R.string.log_export_failed, String.valueOf(e)));
                }
            });

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);

        tvModelState = findViewById(R.id.tvModelState);
        tvModelPath = findViewById(R.id.tvModelPath);
        tvPicked = findViewById(R.id.tvPicked);
        tvStage = findViewById(R.id.tvStage);
        tvLog = findViewById(R.id.tvLog);
        progress = findViewById(R.id.progress);
        spSource = findViewById(R.id.spSource);
        spTarget = findViewById(R.id.spTarget);
        spStyle = findViewById(R.id.spStyle);
        btnStart = findViewById(R.id.btnStart);
        btnExport = findViewById(R.id.btnExport);
        btnCancel = findViewById(R.id.btnCancel);
        btnPickMedia = findViewById(R.id.btnPickMedia);
        btnPickSrt = findViewById(R.id.btnPickSrt);
        btnDownloadModel = findViewById(R.id.btnDownloadModel);
        btnImportModel = findViewById(R.id.btnImportModel);

        mm = new ModelManager(this);
        prefs = new Prefs(this);

        spSource.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, labels(SRC_LABELS)));
        spTarget.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, labels(TGT_LABELS)));
        spStyle.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, labels(STYLE_LABELS)));
        spSource.setSelection(0);
        spTarget.setSelection(0);   // Thai is the default target
        spStyle.setSelection(2);

        btnPickMedia.setOnClickListener(v -> { pendingAction = 1; pickDoc.launch(new String[]{"video/*", "audio/*"}); });
        btnPickSrt.setOnClickListener(v -> { pendingAction = 2; pickDoc.launch(new String[]{"text/plain", "application/x-subrip", "*/*"}); });
        btnImportModel.setOnClickListener(v -> { pendingAction = 3; pickDoc.launch(new String[]{"*/*"}); });
        btnDownloadModel.setOnClickListener(v -> new Thread(() -> runDownloadModel(false)).start());
        btnStart.setOnClickListener(v -> startJob());
        btnCancel.setOnClickListener(v -> { cancelled = true; log(getString(R.string.log_cancel_requested)); });
        btnExport.setOnClickListener(v -> {
            if (cues.isEmpty()) { log(getString(R.string.log_no_subtitles)); return; }
            showExportChooser();
        });

        log(getString(R.string.log_app_start));
        log(getString(R.string.log_model_dir, mm.dir().getAbsolutePath()));
        log(getString(R.string.log_style_tables, ThaiNaturalizer.allTables()));
        refreshModelState();

        // 无 GUI 通道：由 am start / ACTION_VIEW / ACTION_SEND 带进来的文件
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent it) {
        super.onNewIntent(it);
        setIntent(it);
        handleIntent(it);
    }

    /**
     * 把外部 Intent 送进来的文件接到与 SAF 点选完全相同的落点上
     * （pickedMedia / pickedSrt），因此 startJob() 之后完全不需要区分来源。
     *
     * 三类来源，优先级从高到低：
     *   1) --es subx_infile &lt;path|uri&gt;
     *   2) ACTION_SEND 的 Intent.EXTRA_STREAM
     *   3) ACTION_VIEW 的 it.getData()
     *
     * 混入 --ez subx_autostart true 时立刻 startJob()，可做到全程零点击。
     */
    private void handleIntent(Intent it) {
        if (it == null) return;

        String mode = it.getStringExtra(EXTRA_MODE);
        String raw = it.getStringExtra(EXTRA_INFILE);
        Uri u = null;
        boolean auto = it.getBooleanExtra(EXTRA_AUTOSTART, false);

        if (raw != null && !raw.isEmpty()) {
            u = raw.contains("://") ? Uri.parse(raw) : Uri.fromFile(new File(raw));
        } else if (Intent.ACTION_SEND.equals(it.getAction())
                || Intent.ACTION_VIEW.equals(it.getAction())) {
            Uri st = it.getParcelableExtra(Intent.EXTRA_STREAM);
            u = (st != null) ? st : it.getData();
        }

        // 4) 兜底来源：SharedPreferences 注入（root 直接改 subx_prefs.xml）
        //    MIUI 会把 shell 发起的 startActivity 连进程一起杀掉，用无障碍点图标
        //    启动时 Intent 里没有 extra，这条路是唯一可用的自动化入口。
        if (u == null) {
            String dbg = prefs.debugInfile();
            if (dbg == null || dbg.isEmpty()) return;
            raw = dbg.trim();
            if (mode == null || mode.isEmpty()) mode = prefs.debugMode();
            auto = prefs.debugAutostart();
            u = raw.contains("://") ? Uri.parse(raw) : Uri.fromFile(new File(raw));
            log("INTENT prefs << " + u);
        }
        if (u == null) return;

        try {
            getContentResolver().takePersistableUriPermission(
                    u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable ignored) { }

        boolean asSrt = "srt".equalsIgnoreCase(mode);
        if (asSrt) {
            pickedSrt = u;
            pickedMedia = null;
            tvPicked.setText(getString(R.string.picked_srt, nameOf(u)));
        } else {
            pickedMedia = u;
            pickedSrt = null;
            tvPicked.setText(getString(R.string.picked_media, nameOf(u)));
        }
        log("INTENT IN << " + u + (asSrt ? "   [srt]" : "   [media]"));

        if (auto) {
            log("INTENT autostart=true -> startJob()");
            startJob();
        }
    }

    /** Resolve an array of string resource ids into display labels. */
    private String[] labels(int[] ids) {
        String[] out = new String[ids.length];
        for (int i = 0; i < ids.length; i++) out[i] = getString(ids[i]);
        return out;
    }

    // ---------------- language switch ----------------

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, ID_MENU_QWEN, 0, R.string.menu_translator_settings);
        for (int i = 0; i < UI_LANGS.length; i++) {
            menu.add(0, ID_MENU_LANG_BASE + i, i + 1, UI_LANGS[i][1]);
        }
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == ID_MENU_QWEN) {
            startActivity(new Intent(this, QwenSettingsActivity.class));
            return true;
        }
        int li = id - ID_MENU_LANG_BASE;
        if (li >= 0 && li < UI_LANGS.length) {
            applyUiLanguage(UI_LANGS[li][0]);
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    /** "" = follow system locale; otherwise pin the app to that language. */
    private void applyUiLanguage(String code) {
        Locale locale = code.isEmpty()
                ? Locale.getDefault()
                : Locale.forLanguageTag(code);
        Locale.setDefault(locale);
        Configuration cfg = new Configuration(getResources().getConfiguration());
        cfg.setLocale(locale);
        getResources().updateConfiguration(cfg, getResources().getDisplayMetrics());

        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        finish();
    }

    // ---------------- model ----------------

    private void refreshModelState() {
        boolean ready = mm.isReady();
        tvModelState.setText(ready ? R.string.model_ready : R.string.model_missing);
        tvModelState.setTextColor(ready ? 0xFF4FC3F7 : 0xFFFF7043);
        tvModelPath.setText(mm.dir().getAbsolutePath() + "\n" + mm.describe());
    }

    private void runDownloadModel(boolean mirror) {
        try {
            log(getString(R.string.model_progress_download));
            mm.downloadAll(mirror, new ModelManager.Cb() {
                @Override public void onProgress(float ratio, String note) {
                    if (ratio >= 0) ui.post(() -> progress.setProgress((int) (ratio * 100)));
                    ui.post(() -> tvStage.setText(note));
                }
                @Override public boolean isCancelled() { return cancelled; }
            });
            ui.post(() -> { log(getString(R.string.model_download_done)); refreshModelState(); });
        } catch (Exception e) {
            ui.post(() -> {
                log(getString(R.string.model_download_failed, String.valueOf(e)));
                refreshModelState();
            });
        }
    }

    private void importModelFile(Uri uri) {
        String name = nameOf(uri);
        if (!name.endsWith(".onnx") && !name.endsWith(".txt")) {
            log(getString(R.string.model_import_only, name));
            return;
        }
        new Thread(() -> {
            try {
                InputStream in = getContentResolver().openInputStream(uri);
                String target = name.endsWith(".txt") ? ModelManager.FILE_TOKENS : ModelManager.FILE_MODEL;
                mm.importModel(in, target, new ModelManager.Cb() {
                    @Override public void onProgress(float ratio, String note) { ui.post(() -> tvStage.setText(note)); }
                    @Override public boolean isCancelled() { return cancelled; }
                });
                ui.post(() -> {
                    refreshModelState();
                    log(getString(R.string.model_import_done, target));
                });
            } catch (Exception e) {
                ui.post(() -> log(getString(R.string.model_import_failed, String.valueOf(e))));
            }
        }).start();
    }

    // ---------------- job ----------------

    private void startJob() {
        if (running) { log(getString(R.string.log_job_running)); return; }
        if (pickedMedia == null && pickedSrt == null) { log(getString(R.string.log_pick_first)); return; }
        running = true;
        cancelled = false;
        progress.setProgress(0);
        new Thread(this::runJob, "subx-job").start();
    }

    private void runJob() {
        final String src = SRC_CODES[spSource.getSelectedItemPosition()];
        final String tgt = TGT_CODES[spTarget.getSelectedItemPosition()];
        final int style = spStyle.getSelectedItemPosition();
        final int threads = EngineHolder.suggestThreads();

        final Pipeline.Timing timing = new Pipeline.Timing();

        Pipeline.Cb cb = new Pipeline.Cb() {
            @Override public void stage(String s) { ui.post(() -> setStage(s)); }
            @Override public void progress(float r, String note) {
                ui.post(() -> {
                    if (r >= 0) progress.setProgress((int) (Math.max(0, Math.min(1, r)) * 100));
                    setStage(note);
                });
            }
            @Override public void log(String line) { MainActivity.this.log(line); }
            @Override public boolean cancelled() { return cancelled; }
        };

        Translator tr = new Translator();
        try {
            log(getString(R.string.log_backend, prefs.describeBackend()));
            long tStart = SystemClock.uptimeMillis();

            List<SrtFile.Cue> cs;
            if (pickedMedia != null) {
                cs = Pipeline.mediaToCues(this, pickedMedia, mm, src, threads, 60, cb, timing);
            } else {
                cs = Pipeline.srtToCues(this, pickedSrt, cb);
            }
            if (cancelled) throw new InterruptedException("cancelled");
            cues = cs;

            File outDir = new File(mm.dir(), "output");
            outDir.mkdirs();
            String base = baseName(pickedMedia != null ? nameOf(pickedMedia) : nameOf(pickedSrt));

            File fOrig = new File(outDir, base + "_original.srt");
            SrtFile.write(cs, fOrig, 0);
            cb.log(getString(R.string.log_srt_original, fOrig.getAbsolutePath()));

            cb.stage(getString(R.string.log_prepare_translate));
            prefs.applyTo(tr);
            boolean ready = tr.init(src, tgt, cb);
            if (!ready) cb.log(getString(R.string.log_translator_not_ready));

            Pipeline.translateCues(cs, tr, style, cb, timing);
            if (cancelled) throw new InterruptedException("cancelled");

            File fTrans = new File(outDir, base + "_" + tgt + ".srt");
            File fBi = new File(outDir, base + "_bilingual.srt");
            SrtFile.write(cs, fTrans, 1);
            SrtFile.write(cs, fBi, 2);
            lastExportName = fBi.getName();
            cb.log(getString(R.string.log_srt_translated, fTrans.getAbsolutePath()));
            cb.log(getString(R.string.log_srt_bilingual, fBi.getAbsolutePath()));

            timing.totalMs = SystemClock.uptimeMillis() - tStart;
            Log.i(Pipeline.TIMING_TAG, "TOTAL " + timing);
            cb.log(getString(R.string.log_timing, timing.toString(), timing.ratioString()));

            final int count = cs.size();
            ui.post(() -> {
                progress.setProgress(100);
                tvStage.setText(getString(R.string.stage_done, count));
            });
        } catch (InterruptedException e) {
            ui.post(() -> {
                tvStage.setText(R.string.stage_cancelled);
                log(getString(R.string.log_cancelled));
            });
        } catch (Throwable e) {
            ui.post(() -> {
                tvStage.setText(R.string.stage_failed);
                log(getString(R.string.log_job_failed, String.valueOf(e)));
            });
            Log.e(Pipeline.TIMING_TAG, "job failed", e);
        } finally {
            tr.close();
            running = false;
            EngineHolder.hintGc();
        }
    }

    // ---------------- helpers ----------------

    private void log(String s) {
        logBuf.append(s).append('\n');
        if (logBuf.length() > 20000) logBuf.delete(0, logBuf.length() - 20000);
        // 节流：250ms 内只刷一次，避免长任务里主线程被 setText 占满
        long now = SystemClock.uptimeMillis();
        if (now - lastLogPushAt >= 250) {
            lastLogPushAt = now;
            ui.removeCallbacks(logPusher);
            ui.post(logPusher);
        } else {
            ui.removeCallbacks(logPusher);
            ui.postDelayed(logPusher, 250);
        }
    }

    private void pushLogNow() {
        final String snap = logBuf.toString();
        if (snap.contentEquals(tvLog.getText())) return;   // 内容没变就不写，省掉一次 span 分配
        tvLog.setText(snap);
    }

    /**
     * 导出格式三选：ต้นฉบับ（原文）/ ไทย（泰语）/ สองภาษา（双语）。
     * 选完立刻拉起 SAF 保存，写进 Prefs 记住上次选择。
     */
    private void showExportChooser() {
        final String base = baseName(pickedMedia != null ? nameOf(pickedMedia) : nameOf(pickedSrt));
        final String[] items = new String[] {
                "ต้นฉบับ (Original)", "ไทย (Thai)", "สองภาษา (Bilingual)"
        };
        int cur = prefs.exportMode();
        new android.app.AlertDialog.Builder(this)
                .setTitle("เลือกรูปแบบไฟล์ซับ (Export as)")
                .setSingleChoiceItems(items, cur, (d, which) -> {
                    d.dismiss();
                    doExport(base, which);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void doExport(String base, int mode) {
        lastExportMode = mode;
        prefs.setExportMode(mode);
        String suffix;
        if (mode == 0) suffix = "_original.srt";
        else if (mode == 1) suffix = "_" + tgt() + ".srt";
        else suffix = "_bilingual.srt";

        File outDir = new File(mm.dir(), "output");
        outDir.mkdirs();
        File f = new File(outDir, base + suffix);
        try {
            // 无论该格式之前有没有生成过，都按当前 cue 重新写一份，保证内容与所选一致
            SrtFile.write(cues, f, mode);
        } catch (Exception e) {
            log("导出写盘失败：" + e);
            return;
        }
        lastExportName = f.getName();
        log("导出格式：" + (mode == 0 ? "原文" : mode == 1 ? "泰语" : "双语")
                + " · " + f.getAbsolutePath());
        createDoc.launch(lastExportName);
    }

    private String tgt() {
        int i = spTarget.getSelectedItemPosition();
        return (i >= 0 && i < TGT_CODES.length) ? TGT_CODES[i] : "th";
    }

    /** tvStage 去重：文案没变直接返回。 */
    private void setStage(String s) {
        if (s == null) return;
        if (s.equals(lastStage)) return;
        lastStage = s;
        tvStage.setText(s);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW && !running) {
            // 系统内存告急且当前没有任务在跑：主动放掉 239 MB 的 ASR 模型，下次任务再热加载
            EngineHolder.release();
        }
    }

    private String nameOf(Uri uri) {
        String p = uri.getLastPathSegment();
        if (p == null) return "file";
        int i = p.lastIndexOf('/');
        return i >= 0 ? p.substring(i + 1) : p;
    }

    private String baseName(String name) {
        int dot = name.lastIndexOf('.');
        String s = dot > 0 ? name.substring(0, dot) : name;
        return s.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
    }
}

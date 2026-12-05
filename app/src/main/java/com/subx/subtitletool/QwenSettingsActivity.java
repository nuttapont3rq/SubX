package com.subx.subtitletool;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;

/**
 * 翻译引擎设置页 —— 只保留一条链路：SenseVoice(离线 ASR) + Qwen(上下文翻译)。
 *
 * 界面上可调：
 *   - Endpoint 预设一键填充（Groq / DashScope 国内 / DashScope 国际）
 *   - Qwen 模型名
 *   - API key
 *   - 上下文行数（每次请求带多少行邻居一起翻，决定泰语人称与语气一致性）
 *   - 单次请求输入 token 预算
 * 以及一键测试连接。
 */
public class QwenSettingsActivity extends Activity {

    /** 常用 Qwen 模型，可手改成任意模型名。 */
    public static final String[] MODELS = {
            "qwen/qwen3.8-27b",
            "qwen/qwen3-32b",
            "qwen-plus",
            "qwen-max",
            "qwen-turbo",
            "qwen-flash",
            "qwen3-max",
            "qwen-mt-plus",
            "qwen-mt-turbo",
            "qwen-mt-flash",
            "llama-3.3-70b-versatile"
    };

    /** 端点预设：选中即把 URL 填进端点输入框。 */
    public static final String[] PRESET_LABELS = {
            "Groq (Qwen3)", "DashScope 国内", "DashScope 国际"
    };
    public static final String[] PRESET_URLS = {
            QwenClient.DEFAULT_GROQ_ENDPOINT,
            QwenClient.DEFAULT_CHAT_ENDPOINT,
            QwenClient.DEFAULT_INTL_ENDPOINT
    };

    private static final String[] CTX_LABELS = {"4 行", "8 行", "12 行", "20 行", "30 行"};
    private static final int[] CTX_VALUES = {4, 8, 12, 20, 30};

    private Prefs prefs;
    private Spinner spPreset, spModel, spCtx;
    private EditText etKey, etEndpoint, etBudget;
    private TextView tvStatus;
    private Button btnTest, btnSave;

    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_qwen);

        prefs = new Prefs(this);

        spPreset = findViewById(R.id.spQwenPreset);
        spModel = findViewById(R.id.spQwenModel);
        spCtx = findViewById(R.id.spQwenCtx);
        etKey = findViewById(R.id.etQwenKey);
        etEndpoint = findViewById(R.id.etQwenEndpoint);
        etBudget = findViewById(R.id.etQwenBudget);
        tvStatus = findViewById(R.id.tvQwenStatus);
        btnTest = findViewById(R.id.btnQwenTest);
        btnSave = findViewById(R.id.btnQwenSave);

        etBudget.setText(String.valueOf(prefs.qwenInputBudget()));

        // ---- 端点预设 ----
        spPreset.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, PRESET_LABELS));
        spPreset.setSelection(0);
        spPreset.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos >= 0 && pos < PRESET_URLS.length) {
                    etEndpoint.setText(PRESET_URLS[pos]);
                }
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });

        // ---- 模型 ----
        spModel.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, MODELS));
        int mi = 0;
        for (int i = 0; i < MODELS.length; i++) {
            if (MODELS[i].equals(prefs.qwenModel())) {
                mi = i;
                break;
            }
        }
        spModel.setSelection(mi);

        // ---- 上下文行数 ----
        spCtx.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, CTX_LABELS));
        int ci = 2;
        for (int i = 0; i < CTX_VALUES.length; i++) {
            if (CTX_VALUES[i] == prefs.qwenContextLines()) {
                ci = i;
                break;
            }
        }
        spCtx.setSelection(ci);

        // ---- 凭据 ----
        etKey.setText(prefs.qwenKey());
        etKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        etEndpoint.setText(prefs.qwenEndpoint());

        btnTest.setOnClickListener(v -> testConnection());
        btnSave.setOnClickListener(v -> save());

        tvStatus.setText("当前引擎：" + prefs.describeBackend());
    }

    private void save() {
        prefs.saveQwen(etEndpoint.getText().toString(),
                etKey.getText().toString(),
                (String) spModel.getSelectedItem(),
                CTX_VALUES[spCtx.getSelectedItemPosition()]);
        prefs.setQwenInputBudget(intOr(etBudget.getText().toString(), Prefs.DEFAULT_INPUT_BUDGET));
        tvStatus.setText("已保存：" + prefs.describeBackend());
        ui.postDelayed(this::finish, 600);
    }

    private void testConnection() {
        final String key = etKey.getText().toString().trim();
        final String endpoint = etEndpoint.getText().toString().trim();
        final String model = (String) spModel.getSelectedItem();
        if (key.isEmpty()) {
            tvStatus.setText("请先填 API key");
            return;
        }
        btnTest.setEnabled(false);
        tvStatus.setText("正在测试 " + model + " …");
        new Thread(() -> {
            QwenClient c = new QwenClient();
            c.configure(endpoint, key, model);
            c.setTimeouts(10000, 45000);
            String msg;
            try {
                String probe = c.ping();
                msg = "连接成功 · " + model + " 返回：" + QwenClient.truncate(probe, 60);
            } catch (Throwable e) {
                msg = "连接失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            final String out = msg;
            ui.post(() -> {
                tvStatus.setText(out);
                btnTest.setEnabled(true);
            });
        }, "qwen-probe").start();
    }

    /** 输入框解析；空值或非法值回退默认。 */
    private static int intOr(String s, int def) {
        try {
            int v = Integer.parseInt(s == null ? "" : s.trim());
            return v > 0 ? v : def;
        } catch (Throwable e) {
            return def;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 退出即保存，避免忘点保存
        prefs.saveQwen(etEndpoint.getText().toString(),
                etKey.getText().toString(),
                (String) spModel.getSelectedItem(),
                CTX_VALUES[spCtx.getSelectedItemPosition()]);
        prefs.setQwenInputBudget(intOr(etBudget.getText().toString(), Prefs.DEFAULT_INPUT_BUDGET));
    }
}

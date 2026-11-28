package com.meng.audio;

import android.app.Activity;
import android.Manifest;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.PowerManager;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Isolated flexible-target QNN-only loader benchmark. The production audio-separation app is not modified. */
public final class MainActivity extends Activity {
    private static final int PICK_AUDIO = 11;
    private static final int PICK_MODEL = 12;
    private static final int PICK_RUNTIME = 13;
    private static final int PICK_SAVE_OUTPUT = 14;
    private static final int REQUEST_DOWNLOAD_PERMISSION = 15;
    private static final String BACKEND_QNN_DIRECT = "qnn-direct";
    private static final String PREF_OUTPUT_FORMAT = "output_format";
    private static final String PREF_MP3_BITRATE = "mp3_bitrate_kbps";
    private static final int[] MP3_BITRATES_KBPS = {128, 192, 256, 320};
    private static final String[] MP3_BITRATE_LABELS = {"128 kbps", "192 kbps", "256 kbps", "320 kbps"};

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
    private final StringBuilder log = new StringBuilder();
    private volatile boolean busy;
    private volatile boolean qnnReady;
    private volatile Uri audioUri;
    private volatile String audioName = "";
    private volatile PrecompiledQnnPackage.Imported precompiledQnnPackage;
    private volatile QnnTargetCatalog catalog;
    private volatile MdxModelProfile selectedProfile;
    private volatile AudioOutputFormat selectedOutputFormat = AudioOutputFormat.MP3;
    private volatile int selectedMp3BitrateKbps = Mp3Writer.DEFAULT_BITRATE_KBPS;
    private volatile String preparedProfileId = "";
    private volatile List<Uri> latestOutputUris = Collections.emptyList();
    private volatile List<String> latestOutputNames = Collections.emptyList();
    private volatile StreamingPcmPreview activePreview;
    private volatile boolean externalResultPending;
    private volatile boolean pendingExternalRun;
    private List<Uri> pendingSaveUris = Collections.emptyList();
    private List<String> pendingSaveNames = Collections.emptyList();
    private int pendingSaveIndex;
    private int savedOutputCount;
    private List<QnnTargetCatalog.ProfileDef> selectableProfiles = Collections.emptyList();

    private TextView modelTitle;
    private TextView modelDescription;
    private Spinner modelSelector;
    private TextView audioSelection;
    private TextView qnnSelection;
    private TextView mp3BitrateLabel;
    private TextView status;
    private TextView logView;
    private ProgressBar progressBar;
    private ScrollView logScroll;
    private Spinner outputFormatSelector;
    private Spinner mp3BitrateSelector;
    private CheckBox streamPreviewToggle;
    private final List<Button> taskButtons = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("潮汐");
        selectedOutputFormat = AudioOutputFormat.fromPreference(getPreferences(MODE_PRIVATE).getString(PREF_OUTPUT_FORMAT, "MP3"));
        selectedMp3BitrateKbps = getPreferences(MODE_PRIVATE).getInt(PREF_MP3_BITRATE, Mp3Writer.DEFAULT_BITRATE_KBPS);
        if (indexOfBitrate(selectedMp3BitrateKbps) < 0) selectedMp3BitrateKbps = Mp3Writer.DEFAULT_BITRATE_KBPS;

        catalog = QnnTargetCatalog.load(this);
        if (catalog.hasParseError()) {
            selectedProfile = null;
        } else {
            selectedProfile = resolveProfileForDevice();
        }
        selectableProfiles = catalog == null
                ? Collections.<QnnTargetCatalog.ProfileDef>emptyList()
                : catalog.visibleProfiles();

        setContentView(buildUi());
        handleIncomingAudioIntent(getIntent());
        appendLog("=== 潮汐 · 让音乐如潮汐般分明 · v" + appVersion() + " ===");
        appendLog(deviceSummary());
        if (catalog != null && catalog.hasParseError()) {
            appendLog("QNN 目标配置错误：" + catalog.parseError());
        } else if (selectedProfile != null) {
            appendLog("APK 不内置 QNN SDK Runtime 或模型。当前选择：" + selectedProfile.geometrySummary() +
                    "；44.1 kHz 双声道；overlap=12.5%。音频内容不会写入日志。");
            appendLog("隔离加载链：从手机本地导入并校验 Runtime ZIP 与 " + selectedProfile.targetSummary() +
                    "（SoC " + selectedProfile.socModel() + "）Context Binary；QNN HTP/System 由 JNI 从应用私有导入目录 dlopen，Context Binary 由 QNN C API 校验并恢复。CPU EP、ORT CPU session、CPU fallback 均禁用；任何 QNN 初始化或执行失败都报错并停止。正式分离 App 未修改。");
        } else {
            appendLog("当前设备 SoC 无匹配的高通 NPU 目标（需 Snapdragon 8 Gen 1 或更新）。请导入匹配的模型与 Runtime，或在支持的目标设备上运行。");
        }
        if (selectedProfile != null) {
            refreshExternalInputsAsync(selectedProfile);
        } else {
            setStatus("无可用 QNN 目标 · 请确认设备为 Snapdragon 8 Gen 1 及以上");
        }
    }

    /** Match device SoC to a visible profile variant; fall back to the first visible profile. */
    private MdxModelProfile resolveProfileForDevice() {
        if (catalog == null) return null;
        List<QnnTargetCatalog.ProfileDef> visible = catalog.visibleProfiles();
        if (visible.isEmpty()) return null;
        QnnTargetCatalog.VariantDef deviceVariant = catalog.resolveDeviceVariant();
        for (QnnTargetCatalog.ProfileDef def : visible) {
            QnnTargetCatalog.VariantDef variant = null;
            if (deviceVariant != null) {
                for (QnnTargetCatalog.VariantDef v : def.variants) {
                    if (v.socModel == deviceVariant.socModel && v.htpArch == deviceVariant.htpArch) { variant = v; break; }
                }
            }
            if (variant == null && !def.variants.isEmpty()) variant = def.variants.get(0);
            if (variant == null) continue;
            QnnTargetCatalog.RuntimeDef runtime = catalog.runtimeForVariant(variant);
            if (runtime == null) continue;
            return new MdxModelProfile(def, variant, runtime);
        }
        return null;
    }

    private View buildUi() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        ScrollView page = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        content.addView(text("潮汐", 28, true), matchWrap());
        content.addView(text(getString(R.string.app_tagline), 15, false), withTop(matchWrap(), 2));
        String targetTitle = selectedProfile != null
                ? selectedProfile.targetSummary() + " · " + selectedProfile.displayName
                : "无可用高通 NPU 目标";
        modelTitle = text(targetTitle, 20, true);
        content.addView(modelTitle, matchWrap());
        content.addView(text("仅用于隔离基准，不改正式分离 App。APK 不含 QNN SDK Runtime 或模型；请从本机文件分别导入外部运行库包和所选模型。初始化或推理失败会立即报错；不会启用 CPU EP、CPU session 或 CPU 降级。目标从 Snapdragon 8 Gen 1 (SM8450) 起，由设备 SoC 自动匹配。", 14, false), withTop(matchWrap(), 8));

        content.addView(text("选择模型 profile", 17, true), withTop(matchWrap(), 14));
        modelSelector = new Spinner(this);
        List<String> profileLabels = new ArrayList<>();
        for (QnnTargetCatalog.ProfileDef def : selectableProfiles) profileLabels.add(def.displayName);
        ArrayAdapter<String> modelAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                profileLabels.toArray(new String[0]));
        modelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        modelSelector.setAdapter(modelAdapter);
        int initialIndex = initialProfileIndex();
        modelSelector.setSelection(Math.max(0, initialIndex), false);
        modelSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < selectableProfiles.size()) {
                    selectModel(selectableProfiles.get(position));
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        content.addView(modelSelector, withTop(matchWrap(), 4));
        modelDescription = text(selectedProfile != null ? selectedProfile.geometrySummary() : "无可用模型", 13, false);
        content.addView(modelDescription, withTop(matchWrap(), 4));

        Button importModel = button("从本地导入所选模型（.bin；模型 ZIP 也支持）", v -> chooseModel());
        content.addView(importModel, withTop(matchWrap(), 8));
        taskButtons.add(importModel);

        String runtimeDesc = selectedProfile != null
                ? "导入一个 ZIP；ZIP 根目录必须直接包含 " + String.join("、", selectedProfile.runtimeFiles()) +
                  "。该 ZIP 应匹配所选 SoC 的 HTP v" + selectedProfile.htpArch() + " Runtime。"
                : "当前无可用目标；请确认设备 SoC 受支持。";
        content.addView(text("外部 QNN Runtime（" + (selectedProfile != null ? selectedProfile.targetSummary() : "未知目标") + "）", 17, true), withTop(matchWrap(), 14));
        content.addView(text(runtimeDesc, 13, false), withTop(matchWrap(), 4));
        Button importRuntime = button("从本地导入 QNN Runtime ZIP", v -> chooseRuntime());
        content.addView(importRuntime, withTop(matchWrap(), 6));
        taskButtons.add(importRuntime);

        content.addView(button("选择测试音频", v -> chooseAudio()), withTop(matchWrap(), 12));
        audioSelection = text("音频：未选择", 13, false);
        content.addView(audioSelection, withTop(matchWrap(), 4));

        content.addView(text("输出设置", 17, true), withTop(matchWrap(), 16));
        outputFormatSelector = new Spinner(this);
        ArrayAdapter<String> outputFormatAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                new String[]{"WAV", "MP3", "FLAC"});
        outputFormatAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        outputFormatSelector.setAdapter(outputFormatAdapter);
        outputFormatSelector.setSelection(selectedOutputFormat.ordinal(), false);
        content.addView(outputFormatSelector, withTop(matchWrap(), 4));
        mp3BitrateLabel = text("MP3 码率", 13, false);
        content.addView(mp3BitrateLabel, withTop(matchWrap(), 6));
        mp3BitrateSelector = new Spinner(this);
        ArrayAdapter<String> bitrateAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, MP3_BITRATE_LABELS);
        bitrateAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        mp3BitrateSelector.setAdapter(bitrateAdapter);
        mp3BitrateSelector.setSelection(indexOfBitrate(selectedMp3BitrateKbps), false);
        content.addView(mp3BitrateSelector, withTop(matchWrap(), 2));
        content.addView(text("此设置同时用于人声与伴奏残差两轨；成品保存到公共 Download/AudioRuntimeBenchmark，不再另存原音副本。WAV 为 PCM16，FLAC 为 24-bit 无损编码。", 12, false),
                withTop(matchWrap(), 4));
        outputFormatSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                selectedOutputFormat = AudioOutputFormat.values()[position];
                getPreferences(MODE_PRIVATE).edit().putString(PREF_OUTPUT_FORMAT, selectedOutputFormat.name()).apply();
                updateMp3BitrateVisibility();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        mp3BitrateSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                selectedMp3BitrateKbps = MP3_BITRATES_KBPS[position];
                getPreferences(MODE_PRIVATE).edit().putInt(PREF_MP3_BITRATE, selectedMp3BitrateKbps).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        updateMp3BitrateVisibility();

        streamPreviewToggle = new CheckBox(this);
        streamPreviewToggle.setText("推理期间实时试听已完成的目标分块");
        streamPreviewToggle.setChecked(false);
        content.addView(streamPreviewToggle, withTop(matchWrap(), 8));

        content.addView(text("外部模型与 Runtime 状态", 17, true), withTop(matchWrap(), 16));
        qnnSelection = text("模型：未导入；Runtime：未导入", 13, false);
        content.addView(qnnSelection, withTop(matchWrap(), 4));

        content.addView(text("运行基准", 17, true), withTop(matchWrap(), 18));
        String runLabel = selectedProfile != null
                ? "开始 QNN HTP v" + selectedProfile.htpArch() + " 实时分块推理"
                : "开始 QNN 实时分块推理";
        addTaskButton(content, runLabel, BACKEND_QNN_DIRECT);
        content.addView(text("单遍 QNN 推理会流式生成所选模型的人声轨，并由缩放后的原音减人声得到伴奏残差；两轨按当前格式写入公共 Download。CPU 执行路径不启用。", 12, false), withTop(matchWrap(), 8));

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        content.addView(progressBar, withTop(matchWrap(), 14));
        status = text("等待导入外部模型和 QNN Runtime…", 14, true);
        content.addView(status, withTop(matchWrap(), 5));
        Button cancel = button("取消当前任务", v -> {
            cancelRequested.set(true);
            StreamingPcmPreview preview = activePreview;
            if (preview != null) preview.cancel();
            setStatus("正在取消：将在当前安全检查点停止…");
        });
        content.addView(cancel, withTop(matchWrap(), 6));
        taskButtons.add(cancel);

        LinearLayout outputRow = new LinearLayout(this);
        outputRow.setOrientation(LinearLayout.HORIZONTAL);
        Button saveOutputs = button("保存最近音频", v -> saveOutputs());
        Button shareOutputs = button("分享最近音频", v -> shareOutputs());
        outputRow.addView(saveOutputs, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(0, dp(48), 1);
        second.leftMargin = dp(8);
        outputRow.addView(shareOutputs, second);
        content.addView(outputRow, withTop(matchWrap(), 12));
        taskButtons.add(saveOutputs);
        Button shareLog = button("分享运行日志", v -> shareLog());
        content.addView(shareLog, withTop(matchWrap(), 4));

        logView = text("", 12, false);
        logView.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.setFillViewport(false);
        logScroll.addView(logView, matchWrap());
        LinearLayout.LayoutParams logs = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300));
        logs.topMargin = dp(12);
        content.addView(logScroll, logs);

        page.addView(content, matchWrap());
        root.addView(page, matchWrap());
        return root;
    }

    private void updateMp3BitrateVisibility() {
        int visibility = selectedOutputFormat == AudioOutputFormat.MP3 ? View.VISIBLE : View.GONE;
        if (mp3BitrateLabel != null) mp3BitrateLabel.setVisibility(visibility);
        if (mp3BitrateSelector != null) mp3BitrateSelector.setVisibility(visibility);
    }

    private static int indexOfBitrate(int bitrateKbps) {
        for (int i = 0; i < MP3_BITRATES_KBPS.length; i++) {
            if (MP3_BITRATES_KBPS[i] == bitrateKbps) return i;
        }
        return -1;
    }

    private void addTaskButton(LinearLayout content, String label, String backendId) {
        Button task = button(label, v -> runBackend(backendId));
        content.addView(task, withTop(matchWrap(), 6));
        taskButtons.add(task);
    }

    private void chooseAudio() {
        if (busy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, PICK_AUDIO);
    }

    private void handleIncomingAudioIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        Uri incoming = null;
        if (SaltAudioContract.ACTION_SEPARATE.equals(action)) {
            if (Build.VERSION.SDK_INT >= 33) {
                incoming = intent.getParcelableExtra(SaltAudioContract.EXTRA_INPUT_URI, Uri.class);
            } else {
                incoming = intent.getParcelableExtra(SaltAudioContract.EXTRA_INPUT_URI);
            }
            if (incoming == null) incoming = intent.getData();
            externalResultPending = true;
            pendingExternalRun = true;
        } else if (Intent.ACTION_SEND.equals(action)) {
            if (Build.VERSION.SDK_INT >= 33) incoming = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            else incoming = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (incoming == null && intent.getClipData() != null && intent.getClipData().getItemCount() > 0) {
                incoming = intent.getClipData().getItemAt(0).getUri();
            }
            if (incoming == null) incoming = intent.getData();
        }
        if (incoming == null) return;
        audioUri = incoming;
        audioName = displayName(incoming);
        if (audioSelection != null) audioSelection.setText("音频：" + audioName);
        appendLog("已从外部接口接收音频 URI；音频内容不会写入日志");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingAudioIntent(intent);
        maybeStartExternalRequest();
    }

    private void chooseModel() {
        if (busy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/octet-stream"});
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(intent, PICK_MODEL);
    }

    private void chooseRuntime() {
        if (busy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/octet-stream"});
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(intent, PICK_RUNTIME);
    }

    private void selectModel(QnnTargetCatalog.ProfileDef def) {
        if (busy || def == null || catalog == null) return;
        MdxModelProfile resolved = buildProfile(def);
        if (resolved == null) return;
        if (selectedProfile != null && resolved.id.equals(selectedProfile.id)) return;
        selectedProfile = resolved;
        precompiledQnnPackage = null;
        qnnReady = false;
        preparedProfileId = "";
        latestOutputUris = Collections.emptyList();
        latestOutputNames = Collections.emptyList();
        if (modelTitle != null) modelTitle.setText(resolved.targetSummary() + " · " + resolved.displayName);
        if (modelDescription != null) modelDescription.setText(resolved.geometrySummary());
        if (qnnSelection != null) qnnSelection.setText("正在检查外部模型与 Runtime：" + resolved.displayName + "…");
        appendLog("已选择模型：" + resolved.geometrySummary());
        refreshExternalInputsAsync(resolved);
    }

    private MdxModelProfile buildProfile(QnnTargetCatalog.ProfileDef def) {
        QnnTargetCatalog.VariantDef deviceVariant = catalog.resolveDeviceVariant();
        QnnTargetCatalog.VariantDef variant = null;
        if (deviceVariant != null) {
            for (QnnTargetCatalog.VariantDef v : def.variants) {
                if (v.socModel == deviceVariant.socModel && v.htpArch == deviceVariant.htpArch) { variant = v; break; }
            }
        }
        if (variant == null && !def.variants.isEmpty()) variant = def.variants.get(0);
        if (variant == null) return null;
        QnnTargetCatalog.RuntimeDef runtime = catalog.runtimeForVariant(variant);
        if (runtime == null) return null;
        return new MdxModelProfile(def, variant, runtime);
    }

    private int initialProfileIndex() {
        if (selectedProfile == null) return 0;
        for (int i = 0; i < selectableProfiles.size(); i++) {
            if (selectableProfiles.get(i).id.equals(selectedProfile.id)) return i;
        }
        return 0;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_DOWNLOAD_PERMISSION) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            runBackend(BACKEND_QNN_DIRECT);
        } else {
            setStatus("未获公共 Download 目录权限 · 未开始推理");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_SAVE_OUTPUT) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                cancelSaveFlow();
                return;
            }
            saveCurrentOutputTo(data.getData());
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri selected = data.getData();
        if (requestCode == PICK_AUDIO) {
            try {
                getContentResolver().takePersistableUriPermission(selected, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            audioUri = selected;
            audioName = displayName(selected);
            audioSelection.setText("音频：" + audioName);
            appendLog("已选择音频：" + audioName + "（具体内容不写入日志）");
        } else if (requestCode == PICK_MODEL) {
            importModelAsync(selected, selectedProfile, displayName(selected));
        } else if (requestCode == PICK_RUNTIME) {
            importRuntimeAsync(selected, displayName(selected));
        }
    }

    private void refreshExternalInputsAsync(MdxModelProfile requestedProfile) {
        if (busy) return;
        setBusy(true);
        qnnReady = false;
        preparedProfileId = "";
        setStatus("正在校验应用私有目录中的外部模型和 QNN Runtime…");
        worker.execute(() -> {
            PrecompiledQnnPackage.Imported imported = null;
            String modelError = "";
            try { imported = PrecompiledQnnPackage.findInstalled(this, requestedProfile); }
            catch (Exception e) { modelError = concise(e); }
            boolean runtimeReady = false;
            String runtimeError = "";
            try { QnnRuntimePackage.validateInstalled(this, requestedProfile); runtimeReady = true; }
            catch (Exception e) { runtimeError = concise(e); }
            updateExternalInputState(requestedProfile, imported, runtimeReady, modelError, runtimeError);
            setBusy(false);
        });
    }

    private void importModelAsync(Uri uri, MdxModelProfile profile, String sourceName) {
        if (busy) return;
        setBusy(true);
        qnnReady = false;
        setStatus("正在导入并校验所选模型 Context Binary…");
        worker.execute(() -> {
            PrecompiledQnnPackage.Imported imported = null;
            String modelError = "";
            try { imported = PrecompiledQnnPackage.importExternal(this, profile, uri, sourceName); }
            catch (Exception e) { modelError = concise(e); }
            boolean runtimeReady = false;
            String runtimeError = "";
            try { QnnRuntimePackage.validateInstalled(this, profile); runtimeReady = true; }
            catch (Exception e) { runtimeError = concise(e); }
            updateExternalInputState(profile, imported, runtimeReady, modelError, runtimeError);
            setBusy(false);
        });
    }

    private void importRuntimeAsync(Uri uri, String sourceName) {
        if (busy || selectedProfile == null) return;
        MdxModelProfile profile = selectedProfile;
        setBusy(true);
        qnnReady = false;
        setStatus("正在导入并校验外部 " + profile.targetSummary() + " Runtime ZIP…");
        worker.execute(() -> {
            String runtimeError = "";
            boolean runtimeReady = false;
            try {
                QnnRuntimePackage.importExternal(this, profile, uri);
                QnnRuntimePackage.validateInstalled(this, profile);
                runtimeReady = true;
                appendLog("外部 QNN Runtime 已导入并通过固定 SHA-256 校验：" + sourceName + "；目录=" +
                        QnnRuntimePackage.runtimeDirectory(this, profile.htpArch()));
            } catch (Exception e) { runtimeError = concise(e); }
            PrecompiledQnnPackage.Imported imported = null;
            String modelError = "";
            try { imported = PrecompiledQnnPackage.findInstalled(this, profile); }
            catch (Exception e) { modelError = concise(e); }
            updateExternalInputState(profile, imported, runtimeReady, modelError, runtimeError);
            setBusy(false);
        });
    }

    private void updateExternalInputState(MdxModelProfile requestedProfile,
                                          PrecompiledQnnPackage.Imported imported,
                                          boolean runtimeReady, String modelError, String runtimeError) {
        precompiledQnnPackage = imported;
        preparedProfileId = imported == null ? "" : requestedProfile.id;
        qnnReady = imported != null && runtimeReady;
        String modelState = imported == null ? "未就绪" : "已导入并校验 " + imported.binary.length() / (1024 * 1024) + " MiB";
        String runtimeState = runtimeReady ? "已导入并校验 · " + requestedProfile.targetSummary() : "未就绪";
        String details = requestedProfile.displayName + "：模型 " + modelState + "；Runtime " + runtimeState;
        runOnUiThread(() -> { if (qnnSelection != null) qnnSelection.setText(details); });
        appendLog("外部输入状态：" + details +
                (modelError.isEmpty() ? "" : "；model=" + modelError) +
                (runtimeError.isEmpty() ? "" : "；runtime=" + runtimeError) +
                "; CPU_SESSION=disabled; fallback=none");
        setStatus(qnnReady ? "就绪 · 每个任务都会运行 QNN HTP v" + requestedProfile.htpArch() + " 实时分块推理" :
                "QNN 输入未就绪 · 请导入所选模型和 " + requestedProfile.targetSummary() + " Runtime");
    }

    private void runBackend(String backendId) {
        if (!BACKEND_QNN_DIRECT.equals(backendId)) {
            setStatus("拒绝未知执行后端；本 APK 仅支持 QNN HTP");
            return;
        }
        if (busy) return;
        if (audioUri == null) {
            setStatus("请先选择测试音频");
            return;
        }
        MdxModelProfile activeProfile = selectedProfile;
        if (activeProfile == null) {
            setStatus("无可用 QNN 目标 · 请确认设备为 Snapdragon 8 Gen 1 及以上");
            return;
        }
        PrecompiledQnnPackage.Imported packageInfo = precompiledQnnPackage;
        File candidateModel = qnnReady && activeProfile.id.equals(preparedProfileId) && packageInfo != null
                ? packageInfo.binary : null;
        final File selectedModel = candidateModel != null && candidateModel.isFile() ? candidateModel : null;
        if (selectedModel == null) {
            setStatus("请先导入所选模型和 " + activeProfile.targetSummary() + " Runtime");
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQUEST_DOWNLOAD_PERMISSION);
            setStatus("请允许访问公共 Download 目录后再开始推理");
            return;
        }

        AudioOutputFormat activeOutputFormat = selectedOutputFormat;
        int activeMp3BitrateKbps = selectedMp3BitrateKbps;
        boolean enableStreamPreview = streamPreviewToggle != null && streamPreviewToggle.isChecked();

        StreamingPcmPreview previousPreview = activePreview;
        if (previousPreview != null) previousPreview.cancel();
        setBusy(true);
        cancelRequested.set(false);
        progressBar.setProgress(0);
        String selectedName = audioName;
        Uri selectedUri = audioUri;
        appendLog("\n=== 开始 QNN HTP v" + activeProfile.htpArch() + " 实时生成人声与伴奏残差 ===");
        appendLog("音频=" + selectedName + "；模型 profile=" + activeProfile.displayName + "；" +
                activeProfile.geometrySummary() + "；binary=" + selectedModel.getName() + "；overlap=12.5%" +
                "；输出=" + activeOutputFormat.label +
                (activeOutputFormat == AudioOutputFormat.MP3 ? " " + activeMp3BitrateKbps + " kbps" : ""));
        appendLog("外部 QNN Context Binary sha256=" + packageInfo.binarySha256 +
                "；Runtime=" + QnnRuntimePackage.runtimeDirectory(this, activeProfile.htpArch()) +
                "；QNN C API direct load；device_config=default(nullptr); binary_target_soc=" + activeProfile.socModel() +
                "(" + activeProfile.socLabel() + "); htp_arch=v" + activeProfile.htpArch() + "; " +
                "CPU_EP=disabled; CPU_SESSION=disabled; fallback=none; persistent_cache=disabled");

        worker.execute(() -> {
            StreamingPcmPreview preview = null;
            try {
                if (enableStreamPreview) {
                    final StreamingPcmPreview[] previewRef = new StreamingPcmPreview[1];
                    preview = new StreamingPcmPreview(MdxModelConfig.SAMPLE_RATE, () -> {
                        StreamingPcmPreview finished = previewRef[0];
                        if (finished != null) {
                            if (activePreview == finished) activePreview = null;
                            appendLog(finished.summary());
                        }
                    });
                    previewRef[0] = preview;
                    activePreview = preview;
                    appendLog("实时人声试听已启用：每个 overlap-add 人声分块会在后续 QNN 推理继续时送入 AudioTrack。");
                }
                BenchmarkMetrics metrics = new BenchmarkMetrics();
                AudioTaskControl control = new AudioTaskControl() {
                    @Override public void onProgress(String stage, int percent) {
                        runOnUiThread(() -> {
                            if (status != null) status.setText(stage);
                            if (progressBar != null) progressBar.setProgress(Math.max(0, Math.min(100, percent)));
                        });
                    }
                    @Override public boolean isCancelled() { return cancelRequested.get(); }
                    @Override public void onDiagnostic(String detail) { appendLog(detail); }
                };
                BenchmarkAudioPipeline.Result result = BenchmarkAudioPipeline.separate(
                        MainActivity.this, selectedUri, selectedName, activeProfile,
                        selectedModel, activeOutputFormat, activeMp3BitrateKbps,
                        metrics, control, preview);
                if (!result.executionSummary.startsWith("QNN_HTP_DIRECT_OK |")) {
                    throw new IllegalStateException("未取得 QNN HTP graphExecute 成功标记；拒绝报告为分离成功");
                }
                latestOutputUris = result.outputUris;
                latestOutputNames = result.outputNames;
                if (preview != null) preview.finish();
                appendLog("QNN_HTP_STREAMING_SEPARATION_COMPLETE | frames=" + result.frames +
                        "；输出=人声(" + result.outputNames.get(0) + ") + 伴奏残差(" + result.outputNames.get(1) +
                        ")；目录=Download/AudioRuntimeBenchmark；成功写入后清理本次应用缓存副本；不保存原音副本或持久缓存" +
                        (activeOutputFormat == AudioOutputFormat.MP3 ? "；MP3 bitrate=" + activeMp3BitrateKbps + " kbps" : "") +
                        "；CPU_SESSION=disabled; fallback=none");
                appendLog("最终执行判定：" + result.executionSummary);
                setStatus(executionStatus(result.executionSummary, activeProfile.htpArch()));
                appendLog("运行后进程 PSS=" + Debug.getPss() + " KiB；thermal=" + thermalStatus());
                completeExternalResult(result.outputUris, null);
            } catch (InterruptedException e) {
                if (preview != null) preview.cancel();
                appendLog("QNN_TASK_CANCELLED | " + concise(e) + "; CPU_SESSION=disabled; fallback=none");
                setStatus("已取消 · 未启动 CPU session");
                completeExternalResult(null, "分离任务已取消");
            } catch (Throwable e) {
                if (preview != null) preview.cancel();
                latestOutputUris = Collections.emptyList();
                latestOutputNames = Collections.emptyList();
                appendLog("QNN_RUN_FAILED_NO_CPU | " + concise(e) + "; CPU_SESSION=disabled; fallback=none");
                setStatus("运行失败 · QNN only · CPU session 未启动 · 详见日志");
                completeExternalResult(null, concise(e));
            } finally {
                setBusy(false);
            }
        });
    }

    private void shareLog() {
        String text;
        synchronized (log) { text = log.toString(); }
        if (text.isEmpty()) {
            Toast.makeText(this, "暂无日志", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_SUBJECT, (selectedProfile != null ? selectedProfile.targetSummary() : "QNN") + " Runtime Benchmark log");
        share.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(share, "分享日志"));
    }

    private void shareOutputs() {
        if (latestOutputUris == null || latestOutputUris.isEmpty()) {
            Toast.makeText(this, "暂无可分享的分离输出", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            ArrayList<Uri> uris = new ArrayList<>(latestOutputUris);
            if (uris.isEmpty()) throw new IllegalStateException("输出文件不存在");
            Intent share = new Intent(Intent.ACTION_SEND_MULTIPLE);
            share.setType("audio/*");
            share.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ClipData clip = ClipData.newUri(getContentResolver(), "潮汐人声与伴奏残差", uris.get(0));
            for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
            share.setClipData(clip);
            startActivity(Intent.createChooser(share, "分享人声与伴奏残差"));
        } catch (Exception e) {
            Toast.makeText(this, "分享失败：" + concise(e), Toast.LENGTH_LONG).show();
        }
    }

    private void saveOutputs() {
        if (busy) return;
        if (latestOutputUris == null || latestOutputUris.isEmpty()) {
            Toast.makeText(this, "暂无可保存的分离输出", Toast.LENGTH_SHORT).show();
            return;
        }
        pendingSaveUris = new ArrayList<>(latestOutputUris);
        pendingSaveNames = new ArrayList<>(latestOutputNames);
        pendingSaveIndex = 0;
        savedOutputCount = 0;
        launchNextSavePicker();
    }

    private void launchNextSavePicker() {
        if (pendingSaveIndex >= pendingSaveUris.size()) {
            int count = savedOutputCount;
            pendingSaveUris = Collections.emptyList();
            pendingSaveNames = Collections.emptyList();
            pendingSaveIndex = 0;
            Toast.makeText(this, "已保存 " + count + " 个音频文件", Toast.LENGTH_LONG).show();
            return;
        }
        String sourceName = pendingSaveNames.get(pendingSaveIndex);
        Intent picker = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType(outputMimeType(sourceName));
        picker.putExtra(Intent.EXTRA_TITLE, sourceName);
        picker.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            startActivityForResult(picker, PICK_SAVE_OUTPUT);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开系统保存位置：" + concise(e), Toast.LENGTH_LONG).show();
            pendingSaveUris = Collections.emptyList();
            pendingSaveNames = Collections.emptyList();
            pendingSaveIndex = 0;
        }
    }

    private String outputMimeType(String fileName) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        if (name.endsWith(".wav")) return "audio/wav";
        if (name.endsWith(".mp3")) return "audio/mpeg";
        if (name.endsWith(".flac")) return "audio/flac";
        if (name.endsWith(".m4a") || name.endsWith(".mp4")) return "audio/mp4";
        if (name.endsWith(".aac")) return "audio/aac";
        if (name.endsWith(".ogg") || name.endsWith(".opus")) return "audio/ogg";
        if (name.endsWith(".aif") || name.endsWith(".aiff")) return "audio/aiff";
        if (name.endsWith(".amr")) return "audio/AMR";
        return "audio/*";
    }

    private void saveCurrentOutputTo(Uri destination) {
        if (pendingSaveIndex < 0 || pendingSaveIndex >= pendingSaveUris.size()) {
            cancelSaveFlow();
            return;
        }
        Uri source = pendingSaveUris.get(pendingSaveIndex);
        setBusy(true);
        worker.execute(() -> {
            String error = null;
            try (InputStream input = getContentResolver().openInputStream(source);
                 OutputStream output = getContentResolver().openOutputStream(destination)) {
                if (input == null) throw new java.io.IOException("公共 Download 源文件不可读取");
                if (output == null) throw new java.io.IOException("系统未提供可写目标");
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    if (count > 0) output.write(buffer, 0, count);
                }
                output.flush();
            } catch (Exception e) {
                error = concise(e);
            }
            String resultError = error;
            runOnUiThread(() -> {
                setBusy(false);
                if (resultError != null) {
                    Toast.makeText(this, "保存失败：" + resultError, Toast.LENGTH_LONG).show();
                    pendingSaveUris = Collections.emptyList();
                    pendingSaveNames = Collections.emptyList();
                    pendingSaveIndex = 0;
                    return;
                }
                savedOutputCount++;
                pendingSaveIndex++;
                launchNextSavePicker();
            });
        });
    }

    private void cancelSaveFlow() {
        int count = savedOutputCount;
        pendingSaveUris = Collections.emptyList();
        pendingSaveNames = Collections.emptyList();
        pendingSaveIndex = 0;
        Toast.makeText(this, count == 0 ? "已取消保存" : "已保存 " + count + " 个文件，其余已取消",
                Toast.LENGTH_LONG).show();
    }

    private void maybeStartExternalRequest() {
        if (!pendingExternalRun || busy || audioUri == null || !qnnReady) return;
        pendingExternalRun = false;
        runBackend(BACKEND_QNN_DIRECT);
    }

    private void completeExternalResult(List<Uri> files, String error) {
        if (!externalResultPending) return;
        externalResultPending = false;
        runOnUiThread(() -> {
            Intent result = new Intent();
            if (error != null || files == null || files.isEmpty()) {
                result.putExtra(SaltAudioContract.EXTRA_ERROR, error == null ? "没有生成输出文件" : error);
                setResult(RESULT_CANCELED, result);
                finish();
                return;
            }
            try {
                ArrayList<Uri> uris = new ArrayList<>(files);
                if (uris.isEmpty()) throw new IllegalStateException("输出文件不存在");
                result.putParcelableArrayListExtra(SaltAudioContract.EXTRA_OUTPUT_URIS, uris);
                ClipData clip = ClipData.newUri(getContentResolver(), "潮汐人声与伴奏残差", uris.get(0));
                for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
                result.setClipData(clip);
                result.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                setResult(RESULT_OK, result);
            } catch (Exception e) {
                result.putExtra(SaltAudioContract.EXTRA_ERROR, concise(e));
                setResult(RESULT_CANCELED, result);
            }
            finish();
        });
    }

    private void appendLog(String message) {
        String line = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date()) + "  " + message;
        synchronized (log) {
            if (log.length() > 300_000) log.delete(0, log.length() - 200_000);
            log.append(line).append('\n');
        }
        runOnUiThread(() -> {
            if (logView != null) {
                synchronized (log) { logView.setText(log.toString()); }
                if (logScroll != null) logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    private String deviceSummary() {
        return "device=" + Build.MANUFACTURER + "/" + Build.MODEL + "; hardware=" + Build.HARDWARE +
                "; soc=" + socModel() + "; android=" + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")" +
                "; abis=" + Arrays.toString(Build.SUPPORTED_ABIS) + "; cpu_count=" + Runtime.getRuntime().availableProcessors();
    }

    private String socModel() {
        try {
            if (Build.VERSION.SDK_INT >= 31) return String.valueOf(Build.class.getField("SOC_MODEL").get(null));
        } catch (Exception ignored) { }
        return "not-reported";
    }

    private String thermalStatus() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
                return String.valueOf(manager.getCurrentThermalStatus());
            }
        } catch (Exception ignored) { }
        return "not-reported";
    }

    private String appVersion() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return info.versionName == null ? "0.6.1" : info.versionName;
        } catch (PackageManager.NameNotFoundException ignored) {
            return "0.6.1";
        }
    }

    private String displayName(Uri uri) {
        try (android.database.Cursor cursor = getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (index >= 0) return cursor.getString(index);
            }
        } catch (Exception ignored) { }
        return "audio";
    }

    private String concise(Throwable error) {
        String message = error.getMessage();
        return error.getClass().getSimpleName() + (message == null || message.trim().isEmpty() ? "" : ": " + message);
    }

    private String executionStatus(String summary, int htpArch) {
        if (summary != null && summary.startsWith("QNN_HTP_DIRECT_OK |")) {
            return "已完成 · QNN HTP v" + htpArch + " 实时分块推理成功（非硬件利用率测量）";
        }
        return "失败 · QNN HTP 未确认成功 · CPU session 未启动";
    }

    private Button button(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(listener);
        return button;
    }

    private TextView text(String value, int sp, boolean bold) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(sp);
        if (bold) text.setTypeface(null, android.graphics.Typeface.BOLD);
        return text;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams withTop(LinearLayout.LayoutParams params, int topDp) {
        params.topMargin = dp(topDp);
        return params;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void setStatus(String value) {
        runOnUiThread(() -> { if (status != null) status.setText(value); });
    }

    private void setBusy(boolean value) {
        busy = value;
        runOnUiThread(() -> {
            for (Button button : taskButtons) button.setEnabled(!value || button.getText().toString().startsWith("取消"));
            if (modelSelector != null) modelSelector.setEnabled(!value);
            if (!value) maybeStartExternalRequest();
        });
    }

    @Override
    protected void onDestroy() {
        cancelRequested.set(true);
        StreamingPcmPreview preview = activePreview;
        if (preview != null) preview.cancel();
        worker.shutdownNow();
        super.onDestroy();
    }
}

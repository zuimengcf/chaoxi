package com.meng.audio;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.PowerManager;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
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

/**
 * 潮汐配置页。主体能力由 {@link SeparationService} 提供给宿主应用，本页只做配置与验收：
 * 展示设备目标、一键下载/导入模型与 Runtime、列出已生成的分离产物。
 */
public final class MainActivity extends Activity {
    private static final int PICK_AUDIO = 11;
    private static final int PICK_MODEL = 12;
    private static final int PICK_RUNTIME = 13;
    private static final int PICK_SAVE_OUTPUT = 14;
    private static final int REQUEST_DOWNLOAD_PERMISSION = 15;
    private static final String BACKEND_QNN_DIRECT = "qnn-direct";
    private static final String PREF_DOWNLOAD_SOURCE = "download_source";
    private static final String PREF_OUTPUT_FORMAT = "output_format";
    private static final String PREF_MP3_BITRATE = "mp3_bitrate_kbps";
    private static final String STATE_TAB = "ui_tab";
    private static final int[] MP3_BITRATES_KBPS = {64, 96, 128, 192, 256, 320};
    private static final String[] MP3_BITRATE_LABELS = {"64 kbps", "96 kbps", "128 kbps", "192 kbps", "256 kbps", "320 kbps"};

    private static final int TAB_CONFIG = 0;
    private static final int TAB_OUTPUTS = 1;
    private static final int TAB_INFER = 2;
    private static final int TAB_TOOLS = 3;
    private static final int PICK_CONVERT_AUDIO = 16;

    // ---------------- 设计令牌（对齐 SaltAudio「海盐蓝」浅色主题） ----------------
    /** 页面底色：暖白。 */
    private static final int C_BG = 0xFFF3F3F3;
    /** 卡片底色：比底色更亮一档。 */
    private static final int C_CARD = 0xFFFAFAFA;
    /** 强调色：海盐蓝。 */
    private static final int C_ACCENT = 0xFF0470E6;
    /** 强调色的浅底（按钮、选中 Tab 背景）。 */
    private static final int C_ACCENT_SOFT = 0x140470E6;
    /** 主文字。 */
    private static final int C_TEXT = 0xFF1C1E21;
    /** 次级文字。 */
    private static final int C_SUB = 0xFF8A8F9C;
    /** 描边：极淡，卡片轮廓全靠它。 */
    private static final int C_STROKE = 0x1A000000;
    /** 就绪绿 / 未就绪琥珀 / 错误红（与 SaltAudio 状态色一致）。 */
    private static final int C_OK = 0xFF4CAF87;
    private static final int C_WARN = 0xFFC9A15C;
    private static final int C_ERR = 0xFFB3685E;
    /** 卡片圆角。 */
    private static final float RADIUS = 16f;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    private QnnTargetCatalog catalog;
    private MdxModelProfile selectedProfile;
    private volatile boolean busy;
    private HuggingFaceVault.Source downloadSource = HuggingFaceVault.Source.OFFICIAL;
    /** 最近一次探测到的就绪状态，供顶栏胶囊展示。 */
    private volatile int readyStateCache = ChaoxiContract.STATE_UNKNOWN;

    private int currentTab = TAB_CONFIG;

    // ---- 独立推理页（来自 main v0.6.2）----
    private final StringBuilder inferLog = new StringBuilder();
    private volatile boolean qnnReady;
    private volatile Uri audioUri;
    private volatile String audioName = "";
    private volatile PrecompiledQnnPackage.Imported precompiledQnnPackage;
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
    private Spinner modelSelector;
    private TextView modelInfo;
    private TextView inferLogView;
    private ScrollView inferLogScroll;
    private TextView audioSelection;
    private TextView qnnSelection;
    private TextView mp3BitrateLabel;
    private TextView inferStatus;
    private ProgressBar progressBar;
    private Spinner outputFormatSelector;
    private Spinner mp3BitrateSelector;
    private CheckBox streamPreviewToggle;
    private final List<Button> taskButtons = new ArrayList<>();

    // 配置页控件
    private TextView readyStateView;
    private Button importModelButton;
    private Button importRuntimeButton;
    private Button hfModelButton;
    private Button hfRuntimeButton;
    private Button hfSourceButton;
    private TextView logView;
    private ScrollView logScroll;
    /** 顶栏右侧就绪状态胶囊。 */
    private TextView headerStatus;

    // 产物页控件
    private LinearLayout outputList;
    private TextView outputSummary;

    // 三个 Tab 的容器
    private View configPage;
    private View outputsPage;
    private View inferPage;
    private View toolsPage;
    /** 「关于」整页视图；null 表示未打开。 */
    private View aboutPage;
    private TabItem configTab;
    private TabItem outputsTab;
    private TabItem inferTab;
    private TabItem toolsTab;
    // ---- 音频工具页 ----
    private volatile Uri convertUri;
    private volatile String convertName = "";
    private volatile boolean convertBusy;
    private TextView convertSelection;
    private TextView convertEstimate;
    private TextView convertStatus;
    private AudioImporter.ProbeInfo convertProbe;
    private ProgressBar convertProgress;
    private Spinner convertFormatSelector;
    private Spinner convertBitrateSelector;
    private TextView convertBitrateLabel;
    private Button convertButton;
    /** 已渲染到 ChaoxiLog 的第几行，用于增量 append。 */
    private int logRenderCount;
    private String logRenderTail = "";
    /** 日志绑定：页面重建后自动重放历史记录。回调可能来自任意线程，统一切主线程再碰 View。 */
    private final ChaoxiLog.Listener logListener = lines -> {
        runOnUiThread(() -> {
            if (logView == null) return;
            // 增量渲染：ChaoxiLog 只会往后追加（满了从头部丢），没必要每条日志都整段重设，
            // 那样 setText 一回来滚动位置就被弹回顶部，视图跟着上下跳。
            boolean appendable = lines.size() >= logRenderCount && logRenderCount > 0
                    && logRenderCount <= lines.size()
                    && lines.get(logRenderCount - 1).equals(logRenderTail);
            if (appendable) {
                StringBuilder delta = new StringBuilder();
                for (int i = logRenderCount; i < lines.size(); i++) {
                    delta.append(lines.get(i)).append('\n');
                }
                if (delta.length() > 0) logView.append(delta.toString());
            } else {
                logView.setText(join(lines));
            }
            logRenderCount = lines.size();
            logRenderTail = lines.isEmpty() ? "" : lines.get(lines.size() - 1);
            if (logScroll != null) scrollLogToBottom(logScroll, logView);
        });
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ChaoxiLog.init(this);
        setTitle("潮汐 · 分离服务");
        catalog = QnnTargetCatalog.load(this);
        selectedProfile = resolveProfileForDevice();
        downloadSource = loadSavedSource();
        selectableProfiles = catalog == null
                ? Collections.<QnnTargetCatalog.ProfileDef>emptyList()
                : catalog.visibleProfiles();
        selectedOutputFormat = AudioOutputFormat.fromPreference(
                getPreferences(MODE_PRIVATE).getString(PREF_OUTPUT_FORMAT, "MP3"));
        selectedMp3BitrateKbps = getPreferences(MODE_PRIVATE).getInt(PREF_MP3_BITRATE, Mp3Writer.DEFAULT_BITRATE_KBPS);
        if (indexOfBitrate(selectedMp3BitrateKbps) < 0) selectedMp3BitrateKbps = Mp3Writer.DEFAULT_BITRATE_KBPS;
        if (savedInstanceState != null) {
            currentTab = savedInstanceState.getInt(STATE_TAB, TAB_CONFIG);
        }
        setContentView(buildUi());
        ChaoxiLog.addListener(logListener);
        logListener.onLogChanged(ChaoxiLog.snapshot());
        selectTab(currentTab);
        appendLog("=== 潮汐分离服务 v" + appVersion() + " ===");
        appendLog(deviceSummary());
        if (selectedProfile != null) {
            refreshExternalInputsAsync(selectedProfile);
        }
        refreshStateAsync();
        refreshOutputsAsync();
        handleIncomingAudioIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingAudioIntent(intent);
        maybeStartExternalRequest();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_TAB, currentTab);
    }

    @Override
    protected void onDestroy() {
        ChaoxiLog.removeListener(logListener);
        cancelRequested.set(true);
        StreamingPcmPreview preview = activePreview;
        if (preview != null) preview.cancel();
        super.onDestroy();
        worker.shutdownNow();
    }

    private MdxModelProfile resolveProfileForDevice() {
        if (catalog == null || catalog.hasParseError()) return null;
        List<QnnTargetCatalog.ProfileDef> visible = catalog.visibleProfiles();
        if (visible.isEmpty()) return null;
        QnnTargetCatalog.VariantDef deviceVariant = catalog.resolveDeviceVariant();
        for (QnnTargetCatalog.ProfileDef def : visible) {
            QnnTargetCatalog.VariantDef variant = null;
            if (deviceVariant != null) {
                for (QnnTargetCatalog.VariantDef v : def.variants) {
                    if (v.socModel == deviceVariant.socModel && v.htpArch == deviceVariant.htpArch) {
                        variant = v;
                        break;
                    }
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

    // ---------------- 页面骨架 ----------------

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);

        root.addView(buildHeader(), matchWrap());
        root.addView(buildTabBar(), matchWrap());
        updateHeaderStatus();

        // 内容区：三页共存，切换只改可见性（保留滚动位置与状态）
        configPage = buildConfigPage();
        outputsPage = buildOutputsPage();
        inferPage = buildInferPage();
        toolsPage = buildToolsPage();
        root.addView(configPage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(outputsPage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
root.addView(inferPage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(toolsPage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    /** 顶栏：浅色大标题 + 就绪状态胶囊，不用深色块压顶。 */
    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setPadding(dp(20), dp(22), dp(20), dp(10));
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);

        TextView title = text("潮汐", 24, true);
        title.setTextColor(C_TEXT);
        titles.addView(title, matchWrap());

        TextView subtitle = text("人声分离服务 · v" + appVersion(), 12, false);
        subtitle.setTextColor(C_SUB);
        titles.addView(subtitle, withTop(matchWrap(), 3));

        header.addView(titles, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 「关于」入口：ⓘ 图标按钮，点开对话框；不用占一整个 Tab。
        TextView about = text("ⓘ", 20, true);
        about.setTextColor(C_SUB);
        about.setPadding(dp(10), dp(4), dp(6), dp(4));
        about.setOnClickListener(v -> showAboutPage());
        header.addView(about);

        headerStatus = text("检测中", 12, true);
        headerStatus.setPadding(dp(12), dp(6), dp(12), dp(6));
        header.addView(headerStatus);
        return header;
    }

    /** 关于页：独立整页视图，盖在内容层之上；入口仍是顶栏 ⓘ。 */
    private void showAboutPage() {
        if (aboutPage != null) return;
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(C_BG);
        page.setClickable(true); // 吞掉点击，不穿透到下面的页面

        // 顶栏：返回 + 标题，与主页头部同风格
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setPadding(dp(20), dp(22), dp(20), dp(10));
        head.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView back = text("←", 22, true);
        back.setTextColor(C_TEXT);
        back.setPadding(dp(0), dp(0), dp(16), dp(0));
        back.setOnClickListener(v -> closeAboutPage());
        head.addView(back, wrap());
        TextView title = text("关于潮汐", 20, true);
        title.setTextColor(C_TEXT);
        head.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(head, matchWrap());

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        body.setPadding(pad, dp(4), pad, pad);
        scroll.addView(body, matchWrap());
        page.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 版本卡
        LinearLayout versionCard = card();
        versionCard.addView(sectionLabel("版本"), matchWrap());
        infoLine(versionCard, "应用", "潮汐 · 人声分离服务", true);
        infoLine(versionCard, "版本号", appVersion() + "（versionCode " + versionCode() + "）", false);
        infoLine(versionCard, "设备目标", selectedProfile == null ? "未识别" : selectedProfile.targetSummary(), false);
        body.addView(versionCard, withTop(matchWrap(), 2));

        // 引擎与产物卡
        LinearLayout engineCard = card();
        engineCard.addView(sectionLabel("引擎与产物"), matchWrap());
        infoLine(engineCard, "分离引擎", "QNN HTP 直连 C API，预编译 context binary 零转换加载", true);
        infoLine(engineCard, "输出格式", "WAV / MP3 / M4A (AAC) / Opus / FLAC", false);
        infoLine(engineCard, "产物位置", "Download/AudioRuntimeBenchmark", false);
        infoLine(engineCard, "编码器", "LAME（MP3）· MediaCodec（AAC / Opus）· libFLAC（FLAC）", false);
        infoLine(engineCard, "FFT", "JTransforms；推理与编码经有界队列解耦", false);
        body.addView(engineCard, withTop(matchWrap(), 12));

        // 服务模式卡
        LinearLayout serviceCard = card();
        serviceCard.addView(sectionLabel("服务模式"), matchWrap());
        infoLine(serviceCard, "调用方式", "供宿主应用（如 SaltAudio）经 Binder 调用", true);
        infoLine(serviceCard, "协议", "ChaoxiContract 常量（手写 Binder，未用 AIDL）", false);
        body.addView(serviceCard, withTop(matchWrap(), 12));

        // 项目主页卡
        LinearLayout projectCard = card();
        projectCard.addView(sectionLabel("项目主页"), matchWrap());
        projectCard.addView(text("源码、发布记录与使用说明都在这里。", 12, false),
                withTop(matchWrap(), 4));
        linkLine(projectCard, "github.com/zuimengcf/chaoxi", "https://github.com/zuimengcf/chaoxi", true);
        body.addView(projectCard, withTop(matchWrap(), 12));

        // 致谢卡
        LinearLayout creditCard = card();
        creditCard.addView(sectionLabel("引用与致谢"), matchWrap());
        creditCard.addView(text("本项目的推理与编码能力建立在以下开源方案之上。", 12, false),
                withTop(matchWrap(), 4));
        linkLine(creditCard, "MDX-Net · 声源分离网络", "https://github.com/jefflai108/MDX-Net", true);
        linkLine(creditCard, "LAME · MP3 编码器（LGPL）", "https://lame.sourceforge.io/", false);
        linkLine(creditCard, "libFLAC · 无损编码（BSD）", "https://xiph.org/flac/", false);
        linkLine(creditCard, "JTransforms · FFT（MIT）", "https://github.com/wendykierp/JTransforms", false);
        linkLine(creditCard, "Qualcomm QNN / HTP Runtime",
                "https://www.qualcomm.com/developer/software/qualcomm-neural-processing-sdk", false);
        linkLine(creditCard, "SaltAudio · 服务模式宿主", "https://github.com/zuimengcf/SaltAudio", false);
        body.addView(creditCard, withTop(matchWrap(), 12));

        FrameLayout rootFrame = (FrameLayout) findViewById(android.R.id.content);
        aboutPage = page;
        rootFrame.addView(aboutPage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void closeAboutPage() {
        if (aboutPage == null) return;
        ((FrameLayout) findViewById(android.R.id.content)).removeView(aboutPage);
        aboutPage = null;
    }

    @Override
    public void onBackPressed() {
        if (aboutPage != null) {
            closeAboutPage();
            return;
        }
        super.onBackPressed();
    }

    private void infoLine(LinearLayout parent, String label, String value, boolean first) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView k = text(label, 12, false);
        k.setTextColor(C_SUB);
        row.addView(k, new LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView v = text(value, 13, false);
        v.setTextColor(C_TEXT);
        LinearLayout.LayoutParams valueParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(v, valueParams);
        parent.addView(row, withTop(matchWrap(), first ? 8 : 6));
    }

    private void linkLine(LinearLayout parent, String label, String url, boolean first) {
        TextView link = text(label, 13, false);
        link.setTextColor(C_ACCENT);
        link.setPadding(0, dp(6), 0, 0);
        link.setOnClickListener(v -> {
            try {
                startActivity(new android.content.Intent(
                        android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)));
            } catch (Exception ignored) { }
        });
        parent.addView(link, first ? withTop(matchWrap(), 6) : matchWrap());
    }

    private int versionCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Tab 栏：SaltAudio 式「胶囊分段」——选中项浅蓝底圆角，不再是下划线。 */
    private View buildTabBar() {
        android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(16), dp(4), dp(16), dp(12));

        configTab = buildTabItem("配置", TAB_CONFIG);
        outputsTab = buildTabItem("已生成", TAB_OUTPUTS);
        inferTab = buildTabItem("独立推理", TAB_INFER);
        toolsTab = buildTabItem("音频工具", TAB_TOOLS);
        bar.addView(configTab.root, wrap());
        bar.addView(new View(this), new LinearLayout.LayoutParams(dp(8), 1));
        bar.addView(outputsTab.root, wrap());
        bar.addView(new View(this), new LinearLayout.LayoutParams(dp(8), 1));
        bar.addView(inferTab.root, wrap());
        bar.addView(new View(this), new LinearLayout.LayoutParams(dp(8), 1));
        bar.addView(toolsTab.root, wrap());

        // 注意：HorizontalScrollView 里的子 View 高度必须 WRAP_CONTENT，
        // 用 MATCH_PARENT 会把 HSV 自身撑满整个剩余空间，内容页被挤成 0 高。
        scroll.addView(bar, wrap());
        return scroll;
    }

    /** 单个 Tab：胶囊 = 文字 + 圆角底。 */
    private static final class TabItem {
        final LinearLayout root;
        final TextView label;

        TabItem(LinearLayout root, TextView label) {
            this.root = root;
            this.label = label;
        }
    }

    private TabItem buildTabItem(String title, int tab) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(android.view.Gravity.CENTER);
        root.setPadding(dp(18), dp(9), dp(18), dp(9));
        root.setOnClickListener(v -> selectTab(tab));

        TextView label = text(title, 14, true);
        root.addView(label, wrap());
        return new TabItem(root, label);
    }

    private void selectTab(int tab) {
        currentTab = tab;
        if (configPage != null) {
            configPage.setVisibility(tab == TAB_CONFIG ? View.VISIBLE : View.GONE);
        }
        if (outputsPage != null) {
            outputsPage.setVisibility(tab == TAB_OUTPUTS ? View.VISIBLE : View.GONE);
        }
        if (inferPage != null) {
            inferPage.setVisibility(tab == TAB_INFER ? View.VISIBLE : View.GONE);
        }
        if (toolsPage != null) {
            toolsPage.setVisibility(tab == TAB_TOOLS ? View.VISIBLE : View.GONE);
        }
        styleTab(configTab, tab == TAB_CONFIG);
        styleTab(outputsTab, tab == TAB_OUTPUTS);
        styleTab(inferTab, tab == TAB_INFER);
        styleTab(toolsTab, tab == TAB_TOOLS);
        if (tab == TAB_OUTPUTS) refreshOutputsAsync();
    }

    private void styleTab(TabItem item, boolean active) {
        if (item == null) return;
        item.label.setTextColor(active ? C_ACCENT : C_SUB);
        android.graphics.drawable.GradientDrawable pill = new android.graphics.drawable.GradientDrawable();
        pill.setColor(active ? C_ACCENT_SOFT : 0x00000000);
        pill.setCornerRadius(dp(20));
        item.root.setBackground(pull(pill));
    }

    // ---------------- 配置页 ----------------

    private View buildConfigPage() {
        int pad = dp(16);
        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, dp(4), pad, pad);

        // ---- 设备目标卡 ----
        LinearLayout deviceCard = card();
        deviceCard.addView(sectionLabel("设备目标"), matchWrap());
        TextView target = text(selectedProfile != null
                ? selectedProfile.targetSummary() + " · " + selectedProfile.displayName
                : "无可用高通 NPU 目标", 16, true);
        target.setTextColor(selectedProfile != null ? C_TEXT : C_ERR);
        deviceCard.addView(target, withTop(matchWrap(), 5));
        deviceCard.addView(text(selectedProfile != null
                ? selectedProfile.geometrySummary()
                : "需要 Snapdragon 8 Gen 1 (SM8450) 或更新型号", 12, false), withTop(subWrap(), 4));
        content.addView(deviceCard, withTop(matchWrap(), 2));

        // ---- 就绪状态卡 ----
        LinearLayout readyCard = card();
        readyCard.addView(sectionLabel("就绪状态"), matchWrap());
        readyStateView = text("正在检查…", 13, false);
        readyStateView.setTextColor(C_SUB);
        readyCard.addView(readyStateView, withTop(subWrap(), 5));
        content.addView(readyCard, withTop(matchWrap(), 12));

        // ---- 一键下载卡 ----
        LinearLayout downloadCard = card();
        downloadCard.addView(sectionLabel("一键下载"), matchWrap());
        downloadCard.addView(text("从 Hugging Face 获取本机目标对应的模型与 Runtime，" +
                "下载后自动做 SHA-256 校验。国内网络建议切换到镜像。", 12, false), withTop(subWrap(), 5));
        hfSourceButton = chipButton("下载源：" + downloadSource.label, v -> toggleDownloadSource());
        downloadCard.addView(hfSourceButton, withTop(subWrap(), 10));
        hfModelButton = primaryButton("下载并导入模型", v -> downloadModelAsync());
        downloadCard.addView(hfModelButton, withTop(subWrap(), 8));
        hfRuntimeButton = secondaryButton("下载并导入 Runtime", v -> downloadRuntimeAsync());
        downloadCard.addView(hfRuntimeButton, withTop(subWrap(), 8));
        content.addView(downloadCard, withTop(matchWrap(), 12));

        // ---- 手动导入卡 ----
        LinearLayout importCard = card();
        importCard.addView(sectionLabel("手动导入"), matchWrap());
        importCard.addView(text("APK 不内置 QNN Runtime 与模型，请导入与设备目标匹配的文件。" +
                "导入完成后宿主应用即可直接使用。", 12, false), withTop(subWrap(), 5));
        importModelButton = secondaryButton("导入模型（.bin 或模型 ZIP）", v -> chooseModel());
        importCard.addView(importModelButton, withTop(subWrap(), 10));
        importRuntimeButton = secondaryButton("导入 QNN Runtime ZIP", v -> chooseRuntime());
        importCard.addView(importRuntimeButton, withTop(subWrap(), 8));
        importCard.addView(ghostButton("重新检查状态", v -> refreshStateAsync()), withTop(subWrap(), 8));
        content.addView(importCard, withTop(matchWrap(), 12));

        // ---- 运行日志卡：固定高度 + 独立滚动（不套两层 ScrollView，避免滑动手势被抢） ----
        LinearLayout logCard = card();
        logCard.addView(sectionLabel("运行日志"), matchWrap());
        logView = text("", 11, false);
        logView.setTextIsSelectable(true);
        logView.setTextColor(C_SUB);
        logView.setPadding(dp(12), dp(10), dp(12), dp(10));
        logView.setBackgroundColor(0xFFF4F5F7);
        android.graphics.drawable.GradientDrawable logBg = new android.graphics.drawable.GradientDrawable();
        logBg.setColor(0xFFF4F5F7);
        logBg.setCornerRadius(dp(10));
        logView.setBackground(logBg);
        logScroll = new ScrollView(this);
        logScroll.setVerticalScrollBarEnabled(true);
        logScroll.addView(logView, matchWrap());
        LinearLayout.LayoutParams logs = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(200));
        logs.topMargin = dp(10);
        logCard.addView(logScroll, logs);
        logCard.addView(ghostButton("清空日志", v -> ChaoxiLog.clear()), withTop(subWrap(), 10));
        content.addView(logCard, withTop(matchWrap(), 12));

        page.addView(content, matchWrap());
        if (selectedProfile == null) {
            importModelButton.setEnabled(false);
            importRuntimeButton.setEnabled(false);
            hfModelButton.setEnabled(false);
            hfRuntimeButton.setEnabled(false);
            hfSourceButton.setEnabled(false);
        }
        return page;
    }

    // ---------------- 产物页 ----------------

    // ---------------- 音频工具页 ----------------
    private View buildToolsPage() {
        int pad = dp(16);
        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, dp(4), pad, pad);
        LinearLayout card = card();
        card.addView(sectionLabel("音频工具 · 格式转换"), matchWrap());
        card.addView(text("把任意音频（FLAC/MP3/WAV/M4A/OGG…）转成 MP3、M4A、Opus、FLAC 或 WAV，结果存入公共 Download。",
                12, false), withTop(matchWrap(), 4));
        card.addView(secondaryButton("选择音频", v -> chooseConvertAudio()), withTop(matchWrap(), 10));
        convertSelection = text("已选择：未选择", 12, false);
        convertSelection.setTextColor(C_SUB);
        card.addView(convertSelection, withTop(matchWrap(), 6));
        convertEstimate = text("", 12, true);
        convertEstimate.setTextColor(C_ACCENT);
        card.addView(convertEstimate, withTop(matchWrap(), 4));
        convertFormatSelector = new Spinner(this);
        // 注意：顺序必须与 AudioOutputFormat.values()（WAV, MP3, FLAC）一致，否则取错格式
        ArrayAdapter<String> formatAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item,
                AudioOutputFormat.fromAllLabels());
        formatAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        convertFormatSelector.setAdapter(formatAdapter);
        card.addView(convertFormatSelector, withTop(matchWrap(), 8));
        convertBitrateLabel = text("MP3 码率", 12, false);
        convertBitrateLabel.setTextColor(C_SUB);
        card.addView(convertBitrateLabel, withTop(matchWrap(), 6));
        convertBitrateSelector = new Spinner(this);
        ArrayAdapter<String> bitrateAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, MP3_BITRATE_LABELS);
        bitrateAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        convertBitrateSelector.setAdapter(bitrateAdapter);
        convertBitrateSelector.setSelection(indexOfBitrate(Mp3Writer.DEFAULT_BITRATE_KBPS), false);
        card.addView(convertBitrateSelector, withTop(matchWrap(), 2));
        convertButton = primaryButton("开始转换", v -> startConversion());
        card.addView(convertButton, withTop(matchWrap(), 12));
        convertProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        convertProgress.setMax(100);
        convertProgress.setProgress(0);
        card.addView(convertProgress, withTop(matchWrap(), 8));
        convertStatus = text("待命", 12, false);
        convertStatus.setTextColor(C_SUB);
        card.addView(convertStatus, withTop(matchWrap(), 6));
        content.addView(card, withTop(matchWrap(), 2));
        convertFormatSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateConvertBitrateVisibility();
                updateConvertEstimate();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        convertBitrateSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateConvertEstimate();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        updateConvertBitrateVisibility();
        page.addView(content, matchWrap());
        return page;
    }
    private void updateConvertBitrateVisibility() {
        boolean show = convertFormatSelector != null;
        if (show) {
            int pos = Math.max(0, convertFormatSelector.getSelectedItemPosition());
            AudioOutputFormat format = AudioOutputFormat.values()[pos];
            show = format == AudioOutputFormat.MP3 || format == AudioOutputFormat.M4A
                    || format == AudioOutputFormat.OPUS;
        }
        convertBitrateLabel.setVisibility(show ? View.VISIBLE : View.GONE);
        convertBitrateSelector.setVisibility(show ? View.VISIBLE : View.GONE);
    }
    /**
     * 预估输出大小：MP3/WAV 是精确值（码率×时长 / PCM 采样宽×时长），
     * FLAC 按典型无损压缩率（约 60%）估算，仅示意。
     */
    private void updateConvertEstimate() {
        if (convertEstimate == null) return;
        if (convertProbe == null || convertProbe.durationMillis <= 0L) {
            convertEstimate.setText("");
            return;
        }
        AudioOutputFormat format = AudioOutputFormat.values()[
                Math.max(0, convertFormatSelector.getSelectedItemPosition())];
        double seconds = convertProbe.durationMillis / 1000.0;
        long estimateBytes;
        String note;
        switch (format) {
            case MP3: {
                int bitrate = MP3_BITRATES_KBPS[
                        Math.max(0, convertBitrateSelector.getSelectedItemPosition())];
                estimateBytes = (long) (bitrate * 1000.0 * seconds / 8.0);
                note = "精确";
                break;
            }
            case WAV: {
                estimateBytes = (long) (seconds * convertProbe.sampleRate
                        * Math.max(1, convertProbe.channels) * 2L) + 44L;
                note = "精确（PCM16）";
                break;
            }
            case FLAC: {
                estimateBytes = (long) (seconds * convertProbe.sampleRate
                        * Math.max(1, convertProbe.channels) * 2L * 0.6);
                note = "按典型压缩率估";
                break;
            }
            case M4A: {
                int bitrate = MP3_BITRATES_KBPS[
                        Math.max(0, convertBitrateSelector.getSelectedItemPosition())];
                estimateBytes = (long) (bitrate * 1000.0 * seconds / 8.0);
                note = "精确（AAC-LC）";
                break;
            }
            case OPUS: {
                int bitrate = MP3_BITRATES_KBPS[
                        Math.max(0, convertBitrateSelector.getSelectedItemPosition())];
                estimateBytes = (long) (bitrate * 1000.0 * seconds / 8.0);
                note = "精确（Opus）";
                break;
            }
            default:
                return;
        }
        StringBuilder sb = new StringBuilder("预计输出 ")
                .append(OutputLibrary.humanSize(estimateBytes));
        if (convertProbe.sourceBytes > 0L) {
            double ratio = estimateBytes / (double) convertProbe.sourceBytes;
            sb.append(String.format(java.util.Locale.ROOT, " · 压缩率 %.0f%%", ratio * 100.0));
        }
        sb.append("（").append(note).append("）");
        convertEstimate.setText(sb.toString());
    }
    private void chooseConvertAudio() {
        if (convertBusy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(intent, PICK_CONVERT_AUDIO);
    }
    private void setConvertStatus(String message) {
        runOnUiThread(() -> {
            if (convertStatus != null) convertStatus.setText(message);
        });
    }
    private void startConversion() {
        if (convertBusy) return;
        if (convertUri == null) {
            setConvertStatus("请先选择音频");
            return;
        }
        AudioOutputFormat format = AudioOutputFormat.values()[
                Math.max(0, convertFormatSelector.getSelectedItemPosition())];
        int bitrate = MP3_BITRATES_KBPS[Math.max(0, convertBitrateSelector.getSelectedItemPosition())];
        final Uri sourceUri = convertUri;
        final String sourceName = convertName;
        final AudioOutputFormat targetFormat = format;
        final int targetBitrate = bitrate;
        convertBusy = true;
        runOnUiThread(() -> {
            if (convertButton != null) convertButton.setEnabled(false);
            if (convertProgress != null) convertProgress.setProgress(0);
        });
        worker.execute(() -> {
            File workDir = new File(getCacheDir(), "audio-convert-work");
            File output = null;
            try {
                AudioImporter.DecodedPcm pcm = AudioImporter.decodeUri(this, sourceUri, workDir,
                        new AudioTaskControl() {
                            @Override public void onProgress(String stage, int percent) {
                                runOnUiThread(() -> {
                                    if (convertProgress != null) convertProgress.setProgress(percent);
                                });
                                setConvertStatus(stage + " " + percent + "%");
                            }
                            @Override public boolean isCancelled() { return false; }
                        });
                String base = AudioImporter.safeBaseName(sourceName);
                output = new File(workDir, "converted." + targetFormat.extension);
                setConvertStatus("编码 " + targetFormat.label + " …");
                try (AudioOutputWriter writer = AudioOutputWriter.create(output, pcm.sampleRate,
                        targetFormat, targetBitrate);
                     java.io.BufferedInputStream in = new java.io.BufferedInputStream(
                             new java.io.FileInputStream(pcm.rawStereoFloat))) {
                    // 解码管线以 LITTLE_ENDIAN 写 f32，必须按同序读回，否则采样全是乱码
                    byte[] raw = new byte[4096 * 2 * 4];
                    float[] buffer = new float[4096 * 2];
                    long framesLeft = pcm.frames;
                    while (framesLeft > 0) {
                        int frames = (int) Math.min(4096, framesLeft);
                        int bytes = frames * 2 * 4;
                        int read = 0;
                        while (read < bytes) {
                            int n = in.read(raw, read, bytes - read);
                            if (n < 0) throw new java.io.EOFException("PCM 文件提前结束");
                            read += n;
                        }
                        java.nio.FloatBuffer wrapper = java.nio.ByteBuffer.wrap(raw, 0, bytes)
                                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                        wrapper.get(buffer, 0, frames * 2);
                        writer.writeInterleaved(buffer, frames);
                        framesLeft -= frames;
                    }
                }
                String targetName = base + "." + targetFormat.extension;
                Uri published = PublicAudioDownloads.publish(this, output, targetName);
                setConvertStatus("完成：" + targetName);
                appendLog("音频工具：已转换并发布 " + targetName);
            } catch (InterruptedException e) {
                setConvertStatus("已取消");
            } catch (Exception e) {
                setConvertStatus("转换失败：" + concise(e));
                appendLog("音频工具转换失败：" + concise(e));
            } finally {
                convertBusy = false;
                runOnUiThread(() -> {
                    if (convertButton != null) convertButton.setEnabled(true);
                    if (convertProgress != null) convertProgress.setProgress(0);
                });
                if (output != null && output.exists()) output.delete();
                new File(workDir, "convert-source.bin").delete();
                new File(workDir, "convert-decoded.f32").delete();
            }
        });
    }
    private View buildOutputsPage() {
        int pad = dp(16);
        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, dp(4), pad, pad);

        LinearLayout headerCard = card();
        headerCard.addView(sectionLabel("已生成的分离产物"), matchWrap());
        outputSummary = text("正在读取…", 12, false);
        outputSummary.setTextColor(C_SUB);
        headerCard.addView(outputSummary, withTop(subWrap(), 5));
        headerCard.addView(ghostButton("刷新列表", v -> refreshOutputsAsync()), withTop(subWrap(), 10));
        content.addView(headerCard, withTop(matchWrap(), 2));

        outputList = new LinearLayout(this);
        outputList.setOrientation(LinearLayout.VERTICAL);
        content.addView(outputList, withTop(matchWrap(), 4));

        page.addView(content, matchWrap());
        return page;
    }

    private void refreshOutputsAsync() {
        if (outputList == null) return;
        worker.execute(() -> {
            List<OutputLibrary.Item> published = OutputLibrary.listPublished(this);
            List<OutputLibrary.Item> staged = OutputLibrary.listStaged(this);
            runOnUiThread(() -> renderOutputs(published, staged));
        });
    }

    private void renderOutputs(List<OutputLibrary.Item> published, List<OutputLibrary.Item> staged) {
        if (outputList == null) return;
        outputList.removeAllViews();
        long totalBytes = 0L;
        for (OutputLibrary.Item item : published) totalBytes += item.sizeBytes;
        for (OutputLibrary.Item item : staged) totalBytes += item.sizeBytes;
        outputSummary.setText("公共目录 Download/" + PublicAudioDownloads.directoryName()
                + "：" + published.size() + " 个文件"
                + (staged.isEmpty() ? "" : "；临时目录：" + staged.size() + " 个")
                + " · 共 " + OutputLibrary.humanSize(totalBytes));

        if (published.isEmpty()) {
            outputList.addView(text("还没有已发布的产物。\n在 SaltAudio 里发起一次分离后，" +
                    "完成的人声与伴奏会出现在这里。", 12, false), matchWrap());
        }
        for (OutputLibrary.Item item : published) {
            outputList.addView(outputRow(item, published), withTop(matchWrap(), 8));
        }

        if (!staged.isEmpty()) {
            outputList.addView(text("临时目录（未发布）", 15, true), withTop(matchWrap(), 18));
            for (OutputLibrary.Item item : staged) {
                outputList.addView(outputRow(item, staged), withTop(matchWrap(), 8));
            }
        }
    }

    private View outputRow(OutputLibrary.Item item, List<OutputLibrary.Item> siblings) {
        LinearLayout card = card();
        card.setPadding(dp(14), dp(12), dp(14), dp(12));

        // 首行：声部徽标 + 文件名
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView badge = text(item.kindLabel(), 10, true);
        badge.setTextColor(item.kindLabel().contains("人声") ? C_ACCENT : C_OK);
        android.graphics.drawable.GradientDrawable badgeBg = new android.graphics.drawable.GradientDrawable();
        badgeBg.setColor(item.kindLabel().contains("人声") ? C_ACCENT_SOFT : 0x144CAF87);
        badgeBg.setCornerRadius(dp(6));
        badge.setPadding(dp(7), dp(3), dp(7), dp(3));
        badge.setBackground(badgeBg);
        titleRow.addView(badge, wrap());
        TextView name = text(item.displayName, 13, true);
        name.setTextColor(C_TEXT);
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nameParams.leftMargin = dp(8);
        titleRow.addView(name, nameParams);
        card.addView(titleRow, matchWrap());

        String meta = OutputLibrary.humanSize(item.sizeBytes)
                + " · " + OutputLibrary.humanTime(item.modifiedMillis)
                + (item.published ? "" : " · 未发布");
        TextView metaView = text(meta, 11, false);
        metaView.setTextColor(C_SUB);
        card.addView(metaView, withTop(subWrap(), 4));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button play = ghostButton("播放", v -> playOutput(item));
        Button share = ghostButton("分享", v -> shareOutput(item));
        Button delete = ghostButton("删除", v -> confirmDeleteOutput(item, siblings));
        delete.setTextColor(C_ERR);
        LinearLayout.LayoutParams playParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        actions.addView(play, playParams);
        LinearLayout.LayoutParams shareParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        shareParams.leftMargin = dp(8);
        actions.addView(share, shareParams);
        LinearLayout.LayoutParams deleteParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        deleteParams.leftMargin = dp(8);
        actions.addView(delete, deleteParams);
        card.addView(actions, withTop(matchWrap(), 8));
        return card;
    }
    /** 删除确认：同曲的配对声部（人声/伴奏）会一并提示删除。 */
    private void confirmDeleteOutput(OutputLibrary.Item item, List<OutputLibrary.Item> siblings) {
        OutputLibrary.Item pair = findPairedOutput(item, siblings);
        String message = "确定删除「" + item.displayName + "」（"
                + OutputLibrary.humanSize(item.sizeBytes) + "）？"
                + (pair != null ? "\n同曲配对声部「" + pair.displayName + "」（"
                        + OutputLibrary.humanSize(pair.sizeBytes) + "）将一并删除。" : "");
        new AlertDialog.Builder(this)
                .setTitle("删除产物")
                .setMessage(message)
                .setPositiveButton("删除", (dialog, which) -> deleteOutputWithPair(item, pair))
                .setNegativeButton("取消", null)
                .show();
    }
    /** 找同曲另一声部：源曲前缀相同且不是自己（含重名 ` (2)` 变体）。 */
    private OutputLibrary.Item findPairedOutput(OutputLibrary.Item item, List<OutputLibrary.Item> siblings) {
        String base = item.sourceBaseName();
        int stem = item.stemCode();
        for (OutputLibrary.Item other : siblings) {
            if (other == item || other.uri.equals(item.uri)) continue;
            if (other.stemCode() != stem && other.sourceBaseName().equals(base)) return other;
        }
        return null;
    }
    private void deleteOutputWithPair(OutputLibrary.Item item, OutputLibrary.Item pair) {
        final List<OutputLibrary.Item> targets = new ArrayList<>();
        targets.add(item);
        if (pair != null) targets.add(pair);
        worker.execute(() -> {
            int ok = 0;
            long freed = 0L;
            for (OutputLibrary.Item target : targets) {
                if (OutputLibrary.delete(this, target)) {
                    ok++;
                    freed += target.sizeBytes;
                }
            }
            final int okCount = ok;
            final long freedBytes = freed;
            runOnUiThread(() -> {
                appendLog(okCount == targets.size()
                        ? "已删除 " + okCount + " 个产物，释放 " + OutputLibrary.humanSize(freedBytes)
                        : "删除失败（" + okCount + "/" + targets.size() + " 成功）");
                refreshOutputsAsync();
            });
        });
    }

    private void playOutput(OutputLibrary.Item item) {
        if (item == null || item.uri == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(item.uri, mimeFor(item.displayName));
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            appendLog("没有可播放此音频的应用");
        } catch (Exception e) {
            appendLog("播放失败：" + concise(e));
        }
    }

    private void shareOutput(OutputLibrary.Item item) {
        if (item == null || item.uri == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType(mimeFor(item.displayName));
            intent.putExtra(Intent.EXTRA_STREAM, item.uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, "分享产出的音频"));
        } catch (Exception e) {
            appendLog("分享失败：" + concise(e));
        }
    }

    private static String mimeFor(String name) {
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".wav")) return "audio/wav";
        return "audio/*";
    }

    // ---------------- 独立推理页（移植自 main v0.6.2） ----------------

    private View buildInferPage() {
        int pad = dp(16);
        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, dp(4), pad, pad);

        // ---- 模型选择卡 ----
        LinearLayout modelCard = card();
        modelCard.addView(sectionLabel("模型"), matchWrap());
        modelSelector = new Spinner(this);
        List<String> profileLabels = new ArrayList<>();
        for (QnnTargetCatalog.ProfileDef def : selectableProfiles) {
            profileLabels.add(def.displayName);
        }
        ArrayAdapter<String> modelAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, profileLabels.toArray(new String[0]));
        modelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        modelSelector.setAdapter(modelAdapter);
        modelSelector.setSelection(Math.max(0, initialProfileIndex()), false);
        modelSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < selectableProfiles.size()) {
                    selectModel(selectableProfiles.get(position));
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        modelCard.addView(modelSelector, withTop(matchWrap(), 6));
        modelInfo = text(selectedProfile != null
                ? selectedProfile.targetSummary() + " · " + selectedProfile.geometrySummary()
                : "无可用高通 NPU 目标", 12, false);
        modelInfo.setTextColor(C_SUB);
        modelCard.addView(modelInfo, withTop(matchWrap(), 4));
        content.addView(modelCard, withTop(matchWrap(), 2));

        // ---- 音频与输出卡 ----
        LinearLayout audioCard = card();
        audioCard.addView(sectionLabel("音频与输出"), matchWrap());
        audioCard.addView(secondaryButton("选择测试音频", v -> chooseAudio()), withTop(matchWrap(), 8));
        audioSelection = text("音频：未选择", 12, false);
        audioSelection.setTextColor(C_SUB);
        audioCard.addView(audioSelection, withTop(matchWrap(), 6));

        outputFormatSelector = new Spinner(this);
        ArrayAdapter<String> outputFormatAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, AudioOutputFormat.fromAllLabels());
        outputFormatAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        outputFormatSelector.setAdapter(outputFormatAdapter);
        outputFormatSelector.setSelection(selectedOutputFormat.ordinal(), false);
        audioCard.addView(outputFormatSelector, withTop(matchWrap(), 8));
        mp3BitrateLabel = text("码率", 12, false);
        mp3BitrateLabel.setTextColor(C_SUB);
        audioCard.addView(mp3BitrateLabel, withTop(matchWrap(), 6));
        mp3BitrateSelector = new Spinner(this);
        ArrayAdapter<String> bitrateAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, MP3_BITRATE_LABELS);
        bitrateAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        mp3BitrateSelector.setAdapter(bitrateAdapter);
        mp3BitrateSelector.setSelection(indexOfBitrate(selectedMp3BitrateKbps), false);
        audioCard.addView(mp3BitrateSelector, withTop(matchWrap(), 2));
        streamPreviewToggle = new CheckBox(this);
        streamPreviewToggle.setText("推理期间实时试听已完成的目标分块");
        streamPreviewToggle.setChecked(false);
        streamPreviewToggle.setTextColor(C_TEXT);
        audioCard.addView(streamPreviewToggle, withTop(matchWrap(), 6));
        audioCard.addView(text("两轨按当前格式写入公共 Download；WAV 为 PCM16，FLAC 为 24-bit 无损。",
                11, false), withTop(matchWrap(), 6));
        outputFormatSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                selectedOutputFormat = AudioOutputFormat.values()[position];
                getPreferences(MODE_PRIVATE).edit()
                        .putString(PREF_OUTPUT_FORMAT, selectedOutputFormat.name()).apply();
                updateMp3BitrateVisibility();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        mp3BitrateSelector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                selectedMp3BitrateKbps = MP3_BITRATES_KBPS[position];
                getPreferences(MODE_PRIVATE).edit()
                        .putInt(PREF_MP3_BITRATE, selectedMp3BitrateKbps).apply();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        updateMp3BitrateVisibility();
        content.addView(audioCard, withTop(matchWrap(), 12));

        // ---- 外部输入状态卡 ----
        LinearLayout stateCard = card();
        stateCard.addView(sectionLabel("外部模型与 Runtime 状态"), matchWrap());
        qnnSelection = text("正在检查…", 12, false);
        qnnSelection.setTextColor(C_SUB);
        stateCard.addView(qnnSelection, withTop(matchWrap(), 5));
        content.addView(stateCard, withTop(matchWrap(), 12));

        // ---- 运行卡 ----
        LinearLayout runCard = card();
        runCard.addView(sectionLabel("运行"), matchWrap());
        String runLabel = selectedProfile != null
                ? "开始 QNN HTP v" + selectedProfile.htpArch() + " 实时分块推理"
                : "开始 QNN 实时分块推理";
        Button run = primaryButton(runLabel, v -> runBackend(BACKEND_QNN_DIRECT));
        runCard.addView(run, withTop(matchWrap(), 8));
        taskButtons.add(run);
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        runCard.addView(progressBar, withTop(matchWrap(), 10));
        inferStatus = text("等待导入外部模型和 QNN Runtime…", 13, true);
        runCard.addView(inferStatus, withTop(matchWrap(), 5));
        Button cancel = ghostButton("取消当前任务", v -> {
            cancelRequested.set(true);
            StreamingPcmPreview preview = activePreview;
            if (preview != null) preview.cancel();
            setInferStatus("正在取消：将在当前安全检查点停止…");
        });
        runCard.addView(cancel, withTop(matchWrap(), 8));
        taskButtons.add(cancel);
        LinearLayout outputRow = new LinearLayout(this);
        outputRow.setOrientation(LinearLayout.HORIZONTAL);
        Button save = ghostButton("保存最近音频", v -> saveOutputs());
        Button share = ghostButton("分享最近音频", v -> shareOutputs());
        outputRow.addView(save, new LinearLayout.LayoutParams(0, dp(48), 1));
        LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(0, dp(48), 1);
        second.leftMargin = dp(8);
        outputRow.addView(share, second);
        taskButtons.add(save);
        runCard.addView(outputRow, withTop(matchWrap(), 8));
        runCard.addView(ghostButton("分享运行日志", v -> shareInferLog()), withTop(matchWrap(), 4));
        content.addView(runCard, withTop(matchWrap(), 12));

        // ---- 推理日志卡 ----
        LinearLayout logCard = card();
        logCard.addView(sectionLabel("推理日志"), matchWrap());
        inferLogView = text("", 11, false);
        inferLogView.setTextIsSelectable(true);
        inferLogView.setTextColor(C_SUB);
        android.graphics.drawable.GradientDrawable logBg = new android.graphics.drawable.GradientDrawable();
        logBg.setColor(0xFFF4F5F7);
        logBg.setCornerRadius(dp(10));
        inferLogView.setBackground(logBg);
        inferLogView.setPadding(dp(12), dp(10), dp(12), dp(10));
        inferLogScroll = new ScrollView(this);
        inferLogScroll.addView(inferLogView, matchWrap());
        LinearLayout.LayoutParams logs = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(240));
        logs.topMargin = dp(10);
        logCard.addView(inferLogScroll, logs);
        content.addView(logCard, withTop(matchWrap(), 12));

        page.addView(content, matchWrap());
        if (selectedProfile == null) {
            for (Button button : taskButtons) button.setEnabled(false);
        }
        return page;
    }

    private int initialProfileIndex() {
        if (selectedProfile == null) return 0;
        for (int i = 0; i < selectableProfiles.size(); i++) {
            if (selectableProfiles.get(i).id.equals(selectedProfile.id)) return i;
        }
        return 0;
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
        if (modelInfo != null) {
            modelInfo.setText(resolved.targetSummary() + " · " + resolved.geometrySummary());
        }
        if (qnnSelection != null) {
            qnnSelection.setText("正在检查外部模型与 Runtime：" + resolved.displayName + "…");
        }
        appendLog("已选择模型：" + resolved.geometrySummary());
        refreshExternalInputsAsync(resolved);
    }

    private MdxModelProfile buildProfile(QnnTargetCatalog.ProfileDef def) {
        QnnTargetCatalog.VariantDef deviceVariant = catalog.resolveDeviceVariant();
        QnnTargetCatalog.VariantDef variant = null;
        if (deviceVariant != null) {
            for (QnnTargetCatalog.VariantDef v : def.variants) {
                if (v.socModel == deviceVariant.socModel && v.htpArch == deviceVariant.htpArch) {
                    variant = v;
                    break;
                }
            }
        }
        if (variant == null && !def.variants.isEmpty()) variant = def.variants.get(0);
        if (variant == null) return null;
        QnnTargetCatalog.RuntimeDef runtime = catalog.runtimeForVariant(variant);
        if (runtime == null) return null;
        return new MdxModelProfile(def, variant, runtime);
    }

    private void refreshExternalInputsAsync(MdxModelProfile requestedProfile) {
        if (busy) return;
        setBusy(true);
        qnnReady = false;
        preparedProfileId = "";
        setInferStatus("正在校验应用私有目录中的外部模型和 QNN Runtime…");
        worker.execute(() -> {
            PrecompiledQnnPackage.Imported imported = null;
            String modelError = "";
            try {
                imported = PrecompiledQnnPackage.findInstalled(this, requestedProfile);
            } catch (Exception e) {
                modelError = concise(e);
            }
            boolean runtimeReady = false;
            String runtimeError = "";
            try {
                QnnRuntimePackage.validateInstalled(this, requestedProfile);
                runtimeReady = true;
            } catch (Exception e) {
                runtimeError = concise(e);
            }
            updateExternalInputState(requestedProfile, imported, runtimeReady, modelError, runtimeError);
            setBusy(false);
        });
    }

    private void updateExternalInputState(MdxModelProfile requestedProfile,
                                          PrecompiledQnnPackage.Imported imported,
                                          boolean runtimeReady, String modelError, String runtimeError) {
        precompiledQnnPackage = imported;
        preparedProfileId = imported == null ? "" : requestedProfile.id;
        qnnReady = imported != null && runtimeReady;
        String modelState = imported == null
                ? "未就绪" : "已导入并校验 " + imported.binary.length() / (1024 * 1024) + " MiB";
        String runtimeState = runtimeReady
                ? "已导入并校验 · " + requestedProfile.targetSummary() : "未就绪";
        String details = requestedProfile.displayName + "：模型 " + modelState + "；Runtime " + runtimeState;
        runOnUiThread(() -> { if (qnnSelection != null) qnnSelection.setText(details); });
        appendLog("外部输入状态：" + details
                + (modelError.isEmpty() ? "" : "；model=" + modelError)
                + (runtimeError.isEmpty() ? "" : "；runtime=" + runtimeError));
        setInferStatus(qnnReady
                ? "就绪 · 每个任务都会运行 QNN HTP v" + requestedProfile.htpArch() + " 实时分块推理"
                : "QNN 输入未就绪 · 请在「配置」页导入所选模型和 " + requestedProfile.targetSummary() + " Runtime");
    }

    private void updateMp3BitrateVisibility() {
        boolean show = selectedOutputFormat == AudioOutputFormat.MP3
                || selectedOutputFormat == AudioOutputFormat.M4A
                || selectedOutputFormat == AudioOutputFormat.OPUS;
        int visibility = show ? View.VISIBLE : View.GONE;
        if (mp3BitrateLabel != null) mp3BitrateLabel.setVisibility(visibility);
        if (mp3BitrateSelector != null) mp3BitrateSelector.setVisibility(visibility);
    }

    private static int indexOfBitrate(int bitrateKbps) {
        for (int i = 0; i < MP3_BITRATES_KBPS.length; i++) {
            if (MP3_BITRATES_KBPS[i] == bitrateKbps) return i;
        }
        return -1;
    }

    private void chooseAudio() {
        if (busy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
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
            selectTab(TAB_INFER);
        } else if (Intent.ACTION_SEND.equals(action)) {
            if (Build.VERSION.SDK_INT >= 33) {
                incoming = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            } else {
                incoming = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            }
            if (incoming == null && intent.getClipData() != null
                    && intent.getClipData().getItemCount() > 0) {
                incoming = intent.getClipData().getItemAt(0).getUri();
            }
            if (incoming == null) incoming = intent.getData();
            selectTab(TAB_INFER);
        }
        if (incoming == null) return;
        audioUri = incoming;
        audioName = displayName(incoming);
        if (audioSelection != null) audioSelection.setText("音频：" + audioName);
        appendLog("已从外部接口接收音频 URI；音频内容不会写入日志");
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
                result.putExtra(SaltAudioContract.EXTRA_ERROR,
                        error == null ? "没有生成输出文件" : error);
                setResult(RESULT_CANCELED, result);
                finish();
                return;
            }
            try {
                ArrayList<Uri> uris = new ArrayList<>(files);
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

    private void runBackend(String backendId) {
        if (!BACKEND_QNN_DIRECT.equals(backendId)) {
            setInferStatus("拒绝未知执行后端；本应用仅支持 QNN HTP");
            return;
        }
        if (busy) return;
        if (audioUri == null) {
            setInferStatus("请先选择测试音频");
            return;
        }
        MdxModelProfile activeProfile = selectedProfile;
        if (activeProfile == null) {
            setInferStatus("无可用 QNN 目标 · 请确认设备为 Snapdragon 8 Gen 1 及以上");
            return;
        }
        PrecompiledQnnPackage.Imported packageInfo = precompiledQnnPackage;
        File candidateModel = qnnReady && activeProfile.id.equals(preparedProfileId) && packageInfo != null
                ? packageInfo.binary : null;
        final File selectedModel = candidateModel != null && candidateModel.isFile() ? candidateModel : null;
        if (selectedModel == null) {
            setInferStatus("请先导入所选模型和 " + activeProfile.targetSummary() + " Runtime");
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE},
                    REQUEST_DOWNLOAD_PERMISSION);
            setInferStatus("请允许访问公共 Download 目录后再开始推理");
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
        appendInferLog("=== 开始 QNN HTP v" + activeProfile.htpArch() + " 实时生成人声与伴奏残差 ===");
        appendInferLog("音频=" + selectedName + "；模型 profile=" + activeProfile.displayName + "；"
                + activeProfile.geometrySummary() + "；binary=" + selectedModel.getName()
                + "；overlap=12.5%；输出=" + activeOutputFormat.label
                + (activeOutputFormat == AudioOutputFormat.MP3
                ? " " + activeMp3BitrateKbps + " kbps" : ""));
        worker.execute(() -> {
            StreamingPcmPreview preview = null;
            try {
                if (enableStreamPreview) {
                    final StreamingPcmPreview[] previewRef = new StreamingPcmPreview[1];
                    preview = new StreamingPcmPreview(MdxModelConfig.SAMPLE_RATE, () -> {
                        StreamingPcmPreview finished = previewRef[0];
                        if (finished != null) {
                            if (activePreview == finished) activePreview = null;
                            appendInferLog(finished.summary());
                        }
                    });
                    previewRef[0] = preview;
                    activePreview = preview;
                    appendInferLog("实时人声试听已启用：每个 overlap-add 人声分块会在后续推理继续时送入 AudioTrack；"
                            + "队列满时丢弃新块，不会为等播放而拖慢推理");
                }
                BenchmarkMetrics metrics = new BenchmarkMetrics();
                AudioTaskControl control = new AudioTaskControl() {
                    @Override public void onProgress(String stage, int percent) {
                        runOnUiThread(() -> {
                            if (inferStatus != null) inferStatus.setText(stage);
                            if (progressBar != null) {
                                progressBar.setProgress(Math.max(0, Math.min(100, percent)));
                            }
                        });
                    }
                    @Override public boolean isCancelled() { return cancelRequested.get(); }
                    @Override public void onDiagnostic(String detail) { appendInferLog(detail); }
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
                appendInferLog("分离完成 | frames=" + result.frames
                        + "；输出=人声(" + result.outputNames.get(0) + ") + 伴奏残差("
                        + result.outputNames.get(1) + ")"
                        + (activeOutputFormat == AudioOutputFormat.MP3
                        ? "；MP3 bitrate=" + activeMp3BitrateKbps + " kbps" : ""));
                appendInferLog("最终执行判定：" + result.executionSummary);
                setInferStatus("已完成 · QNN HTP v" + activeProfile.htpArch() + " 实时分块推理成功");
                appendInferLog("运行后进程 PSS=" + Debug.getPss() + " KiB；thermal=" + thermalStatus());
                completeExternalResult(result.outputUris, null);
            } catch (InterruptedException e) {
                if (preview != null) preview.cancel();
                appendInferLog("QNN_TASK_CANCELLED | " + concise(e));
                setInferStatus("已取消 · 未启动 CPU session");
                completeExternalResult(null, "分离任务已取消");
            } catch (Throwable e) {
                if (preview != null) preview.cancel();
                latestOutputUris = Collections.emptyList();
                latestOutputNames = Collections.emptyList();
                appendInferLog("QNN_RUN_FAILED_NO_CPU | " + concise(e));
                setInferStatus("运行失败 · QNN only · CPU session 未启动 · 详见日志");
                completeExternalResult(null, concise(e));
            } finally {
                setBusy(false);
            }
        });
    }

    private void shareInferLog() {
        String text;
        synchronized (inferLog) { text = inferLog.toString(); }
        if (text.isEmpty()) {
            Toast.makeText(this, "暂无日志", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_SUBJECT, (selectedProfile != null
                ? selectedProfile.targetSummary() : "QNN") + " 推理日志");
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

    private static String outputMimeType(String fileName) {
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

    private void setInferStatus(String value) {
        runOnUiThread(() -> { if (inferStatus != null) inferStatus.setText(value); });
    }

    private void appendInferLog(String message) {
        String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT).format(new Date())
                + "  " + message;
        boolean trimmed;
        synchronized (inferLog) {
            trimmed = inferLog.length() > 300_000;
            if (trimmed) inferLog.delete(0, inferLog.length() - 200_000);
            inferLog.append(line).append('\n');
        }
        final boolean rebuilt = trimmed;
        runOnUiThread(() -> {
            TextView view = inferLogView;
            if (view == null) return;
            if (rebuilt) {
                // 环形截断过，内存里的字符串和视图已经对不上，只能整段重设
                synchronized (inferLog) { view.setText(inferLog.toString()); }
            } else {
                // 增量追加：setText 会把滚动位置弹回顶部，每来一条日志视图就上下跳一次
                view.append(line + "\n");
            }
            // 只在用户本来就停在底部时才自动跟随；往上翻看历史时不该被新日志拽回去
            if (inferLogScroll != null) scrollLogToBottom(inferLogScroll, view);
        });
    }

    /** 日志视图当前是否贴在底部（留一点容差，避免刚滚到底的临界值判成 false）。 */
    private boolean scrollNearBottom(ScrollView scroll) {
        View child = scroll.getChildAt(0);
        if (child == null) return true;
        return scroll.getScrollY() + scroll.getHeight() >= child.getMeasuredHeight() - dp(32);
    }

    /**
     * 把日志滚到底。
     *
     * 用 scrollTo 而不是 fullScroll(FOCUS_DOWN)：后者会顺着焦点往祖先找可滚动容器，
     * 外层页面那个 ScrollView 于是也跟着滚，表现就是「整个页面自己上下滑」。
     */
    private void scrollLogToBottom(ScrollView scroll, TextView content) {
        if (!scrollNearBottom(scroll)) return;
        scroll.post(() -> {
            if (content == null) return;
            int target = Math.max(0, content.getMeasuredHeight() - scroll.getHeight());
            scroll.scrollTo(0, target);
        });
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

    // ---------------- 选择与导入 ----------------

    private void chooseModel() {
        if (busy) return;
        startActivityForResult(pickDocumentIntent(), PICK_MODEL);
    }

    private void chooseRuntime() {
        if (busy) return;
        startActivityForResult(pickDocumentIntent(), PICK_RUNTIME);
    }

    private Intent pickDocumentIntent() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES,
                new String[]{"application/zip", "application/octet-stream"});
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return intent;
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
        Uri uri = data.getData();
        String name = displayName(uri);
        if (requestCode == PICK_MODEL) {
            importModelAsync(uri, name);
            if (selectedProfile != null) refreshExternalInputsAsync(selectedProfile);
        } else if (requestCode == PICK_RUNTIME) {
            importRuntimeAsync(uri, name);
            if (selectedProfile != null) refreshExternalInputsAsync(selectedProfile);
        } else if (requestCode == PICK_AUDIO) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            audioUri = uri;
            audioName = name;
            if (audioSelection != null) audioSelection.setText("音频：" + audioName);
            appendLog("已选择音频：" + audioName);
        } else if (requestCode == PICK_CONVERT_AUDIO) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            convertUri = uri;
            convertName = name;
            if (convertSelection != null) convertSelection.setText("已选择：" + convertName);
            convertProbe = null;
            if (convertEstimate != null) convertEstimate.setText("读取时长…");
            worker.execute(() -> {
                AudioImporter.ProbeInfo probe = AudioImporter.probeUri(this, uri);
                convertProbe = probe;
                runOnUiThread(() -> {
                    if (convertSelection != null && probe != null && probe.durationMillis > 0L) {
                        long totalSeconds = probe.durationMillis / 1000L;
                        convertSelection.setText("已选择：" + convertName + "（"
                                + (totalSeconds / 60) + ":" + String.format(java.util.Locale.ROOT, "%02d", totalSeconds % 60)
                                + (probe.sampleRate > 0 ? " · " + probe.sampleRate + " Hz" : "")
                                + (probe.sourceBytes > 0 ? " · " + OutputLibrary.humanSize(probe.sourceBytes) : "") + "）");
                    }
                    updateConvertEstimate();
                });
            });
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_DOWNLOAD_PERMISSION) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            runBackend(BACKEND_QNN_DIRECT);
        } else {
            setInferStatus("未获公共 Download 目录权限 · 未开始推理");
        }
    }

    private HuggingFaceVault.Source loadSavedSource() {
        String saved = getPreferences(MODE_PRIVATE).getString(PREF_DOWNLOAD_SOURCE, "");
        try {
            if (saved != null && !saved.isEmpty()) return HuggingFaceVault.Source.valueOf(saved);
        } catch (IllegalArgumentException ignored) { }
        return HuggingFaceVault.Source.OFFICIAL;
    }

    private void toggleDownloadSource() {
        downloadSource = downloadSource == HuggingFaceVault.Source.OFFICIAL
                ? HuggingFaceVault.Source.MIRROR
                : HuggingFaceVault.Source.OFFICIAL;
        getPreferences(MODE_PRIVATE).edit()
                .putString(PREF_DOWNLOAD_SOURCE, downloadSource.name())
                .apply();
        if (hfSourceButton != null) {
            hfSourceButton.setText("下载源：" + downloadSource.label + "（点击切换）");
        }
        appendLog("下载源切换为 " + downloadSource.label + "（" + downloadSource.baseUrl() + "）");
    }

    private void downloadModelAsync() {
        MdxModelProfile profile = selectedProfile;
        if (profile == null || busy) return;
        setBusy(true);
        appendLog("开始下载模型：" + HuggingFaceVault.modelPath(profile));
        HuggingFaceVault.Source source = downloadSource;
        worker.execute(() -> {
            String error = "";
            try {
                HuggingFaceVault.downloadAndImportModel(this, profile, source,
                        (stage, done, total) -> appendLog(stage + " " + OutputLibrary.humanSize(done)
                                + (total > 0 ? " / " + OutputLibrary.humanSize(total) : "")));
            } catch (Exception e) {
                error = concise(e);
            }
            String finalError = error;
            runOnUiThread(() -> {
                appendLog(finalError.isEmpty() ? "模型下载并导入成功" : "模型下载失败：" + finalError);
                setBusy(false);
                refreshStateAsync();
            });
        });
    }

    private void downloadRuntimeAsync() {
        MdxModelProfile profile = selectedProfile;
        if (profile == null || busy) return;
        setBusy(true);
        appendLog("开始下载 Runtime：" + HuggingFaceVault.runtimePath(profile));
        HuggingFaceVault.Source source = downloadSource;
        worker.execute(() -> {
            String error = "";
            try {
                HuggingFaceVault.downloadAndImportRuntime(this, profile, source,
                        (stage, done, total) -> appendLog(stage + " " + OutputLibrary.humanSize(done)
                                + (total > 0 ? " / " + OutputLibrary.humanSize(total) : "")));
            } catch (Exception e) {
                error = concise(e);
            }
            String finalError = error;
            runOnUiThread(() -> {
                appendLog(finalError.isEmpty() ? "Runtime 下载并导入成功" : "Runtime 下载失败：" + finalError);
                setBusy(false);
                refreshStateAsync();
            });
        });
    }

    private void importModelAsync(Uri uri, String sourceName) {
        MdxModelProfile profile = selectedProfile;
        if (profile == null) return;
        setBusy(true);
        appendLog("开始导入模型：" + sourceName);
        worker.execute(() -> {
            String error = "";
            try {
                PrecompiledQnnPackage.importExternal(this, profile, uri, sourceName);
            } catch (Exception e) {
                error = concise(e);
            }
            String finalError = error;
            runOnUiThread(() -> {
                appendLog(finalError.isEmpty() ? "模型导入成功" : "模型导入失败：" + finalError);
                setBusy(false);
                refreshStateAsync();
            });
        });
    }

    private void importRuntimeAsync(Uri uri, String sourceName) {
        MdxModelProfile profile = selectedProfile;
        if (profile == null) return;
        setBusy(true);
        appendLog("开始导入 Runtime：" + sourceName);
        worker.execute(() -> {
            String error = "";
            try {
                QnnRuntimePackage.importExternal(this, profile, uri);
                QnnRuntimePackage.validateInstalled(this, profile);
            } catch (Exception e) {
                error = concise(e);
            }
            String finalError = error;
            runOnUiThread(() -> {
                appendLog(finalError.isEmpty() ? "Runtime 导入成功" : "Runtime 导入失败：" + finalError);
                setBusy(false);
                refreshStateAsync();
            });
        });
    }

    private void updateHeaderStatus() {
        if (headerStatus == null) return;
        int ready = ChaoxiContract.STATE_UNKNOWN;
        String label = "检测中";
        int bg = 0x140470E6;
        int fg = C_ACCENT;
        if (selectedProfile == null || catalog == null || catalog.hasParseError()) {
            label = "不受支持";
            bg = 0x14B3685E;
            fg = C_ERR;
        } else if (readyStateCache != ChaoxiContract.STATE_UNKNOWN) {
            ready = readyStateCache;
            if (ready == ChaoxiContract.STATE_READY) {
                label = "就绪";
                bg = 0x144CAF87;
                fg = C_OK;
            } else if (ready == ChaoxiContract.STATE_NOT_READY) {
                label = "未就绪";
                bg = 0x14C9A15C;
                fg = C_WARN;
            } else {
                label = "不可用";
                bg = 0x14B3685E;
                fg = C_ERR;
            }
        }
        styleHeaderStatus(label, fg, bg);
    }

    private void refreshStateAsync() {
        final TextView target = readyStateView;
        if (target == null) return;
        MdxModelProfile profile = selectedProfile;
        if (profile == null || catalog == null || catalog.hasParseError()) {
            target.setText(catalog != null && catalog.hasParseError()
                    ? "目标配置错误：" + catalog.parseError()
                    : "无可用目标 · 当前设备不受支持");
            return;
        }
        target.setText("正在检查…");
        worker.execute(() -> {
            String model;
            String runtime;
            try {
                PrecompiledQnnPackage.Imported imported = PrecompiledQnnPackage.findInstalled(this, profile);
                model = imported == null ? "未导入" : null;
            } catch (Exception e) {
                model = "校验失败：" + concise(e);
            }
            try {
                QnnRuntimePackage.validateInstalled(this, profile);
                runtime = null;
            } catch (Exception e) {
                runtime = "未导入或校验失败";
            }
            String modelState = model;
            String runtimeState = runtime;
            runOnUiThread(() -> {
                boolean ready = modelState == null && runtimeState == null;
                target.setText("模型：" + (modelState == null ? "已就绪" : modelState)
                        + "\nRuntime：" + (runtimeState == null ? "已就绪" : runtimeState)
                        + "\n\n" + (ready
                        ? "✓ 配置完成，SaltAudio 可直接调用分离功能"
                        : "请补全上方缺失项"));
                readyStateCache = ready ? ChaoxiContract.STATE_READY : ChaoxiContract.STATE_NOT_READY;
                updateHeaderStatus();
            });
        });
    }

    private void setBusy(boolean value) {
        busy = value;
        runOnUiThread(() -> {
            boolean enabled = !value && selectedProfile != null;
            if (importModelButton != null) importModelButton.setEnabled(enabled);
            if (importRuntimeButton != null) importRuntimeButton.setEnabled(enabled);
            if (hfModelButton != null) hfModelButton.setEnabled(enabled);
            if (hfRuntimeButton != null) hfRuntimeButton.setEnabled(enabled);
            if (hfSourceButton != null) hfSourceButton.setEnabled(enabled);
            for (Button button : taskButtons) button.setEnabled(enabled);
            if (modelSelector != null) modelSelector.setEnabled(!value);
            if (!value) maybeStartExternalRequest();
        });
    }

    private void appendLog(String message) {
        ChaoxiLog.append(this, message);
    }

    private static String join(List<String> lines) {
        StringBuilder builder = new StringBuilder();
        for (String line : lines) {
            if (builder.length() > 0) builder.append('\n');
            builder.append(line);
        }
        return builder.toString();
    }

    private String deviceSummary() {
        return "device=" + android.os.Build.MANUFACTURER + "/" + android.os.Build.MODEL
                + "; soc=" + socModel() + "; android=" + android.os.Build.VERSION.RELEASE
                + " (API " + android.os.Build.VERSION.SDK_INT + ")";
    }

    private String socModel() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                return String.valueOf(android.os.Build.class.getField("SOC_MODEL").get(null));
            }
        } catch (Exception ignored) { }
        return "not-reported";
    }

    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private String displayName(Uri uri) {
        if (uri == null) return "";
        try (android.database.Cursor cursor = getContentResolver().query(
                uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (column >= 0 && !cursor.isNull(column)) return cursor.getString(column);
            }
        } catch (Exception ignored) { }
        String lastSegment = uri.getLastPathSegment();
        return lastSegment == null ? "" : lastSegment;
    }

    private static String concise(Throwable throwable) {
        if (throwable == null) return "未知错误";
        String message = throwable.getMessage();
        return message == null || message.isEmpty()
                ? throwable.getClass().getSimpleName()
                : message;
    }

    // ---------------- 控件工厂（SaltAudio 风格） ----------------

    /** 卡片容器：亮底 + 细描边 + 16dp 圆角。 */
    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(C_CARD);
        bg.setCornerRadius(dp((int) RADIUS));
        bg.setStroke(dp(1), C_STROKE);
        card.setBackground(bg);
        return card;
    }

    /** 卡内小节标题：小号、次级色、全大写字距感（用加粗小字近似）。 */
    private TextView sectionLabel(String value) {
        TextView view = text(value, 12, true);
        view.setTextColor(C_SUB);
        return view;
    }

    /** 主按钮：海盐蓝实底、白字、圆角。 */
    private Button primaryButton(String label, View.OnClickListener listener) {
        Button button = baseButton(label, listener);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(C_ACCENT);
        bg.setCornerRadius(dp(12));
        button.setBackground(bg);
        button.setTextColor(0xFFFFFFFF);
        return button;
    }

    /** 次按钮：浅蓝底、蓝字、圆角。 */
    private Button secondaryButton(String label, View.OnClickListener listener) {
        Button button = baseButton(label, listener);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(C_ACCENT_SOFT);
        bg.setCornerRadius(dp(12));
        button.setBackground(bg);
        button.setTextColor(C_ACCENT);
        return button;
    }

    /** 幽灵按钮：透明底、细描边、主文字色，用于低频操作。 */
    private Button ghostButton(String label, View.OnClickListener listener) {
        Button button = baseButton(label, listener);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0x00000000);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), C_STROKE);
        button.setBackground(bg);
        button.setTextColor(C_TEXT);
        return button;
    }

    /** 胶囊小按钮：用于「下载源」这类状态切换。 */
    private Button chipButton(String label, View.OnClickListener listener) {
        Button button = baseButton(label, listener);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(C_ACCENT_SOFT);
        bg.setCornerRadius(dp(18));
        button.setBackground(bg);
        button.setTextColor(C_ACCENT);
        button.setTextSize(12);
        button.setPadding(dp(14), dp(7), dp(14), dp(7));
        return button;
    }

    private Button baseButton(String label, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setPadding(dp(16), dp(11), dp(16), dp(11));
        button.setStateListAnimator(null);
        button.setOnClickListener(listener);
        return button;
    }

    private TextView text(String value, int sp, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(C_TEXT);
        if (bold) view.setTypeface(null, android.graphics.Typeface.BOLD);
        return view;
    }

    /** 就绪状态胶囊（顶栏）：文案 + 状态色由调用方给定。 */
    private void styleHeaderStatus(String label, int fg, int bg) {
        if (headerStatus == null) return;
        headerStatus.setText(label);
        headerStatus.setTextColor(fg);
        android.graphics.drawable.GradientDrawable pill = new android.graphics.drawable.GradientDrawable();
        pill.setColor(bg);
        pill.setCornerRadius(dp(14));
        headerStatus.setBackground(pill);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** 卡内内容行的 LayoutParams：宽度吃满、不吸卡片内边距。 */
    private LinearLayout.LayoutParams subWrap() {
        return matchWrap();
    }

    private LinearLayout.LayoutParams withTop(LinearLayout.LayoutParams params, int topDp) {
        params.topMargin = dp(topDp);
        return params;
    }

    /** 21+ 上 setBackground(Resource) 与 setBackground(Drawable) 不同名，包一层避免笔误。 */
    private android.graphics.drawable.Drawable pull(android.graphics.drawable.Drawable drawable) {
        return drawable;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

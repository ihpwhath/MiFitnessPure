package io.github.hao1196561270.mifitnessadaway;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * 模块设置页：纯 Android Framework（API 26–37，零外部依赖）实现的现代 Material You 3 /
 * HyperOS 风格分组卡片界面。通过 libxposed RemotePreferences 与目标进程实时同步配置。
 */
public class SettingsActivity extends Activity implements XposedServiceHelper.OnServiceListener {

    private static final String UI_PREFS = "adaway_ui";
    private static final String DEFAULT_EXPORT_PATH = "Download";
    private static final String GITHUB_URL = "https://github.com/ihpwhath/MiFitnessPure";
    private static final long BIND_TIMEOUT_MS = 1200L;

    private static final int BIND_CONNECTING = 0;
    private static final int BIND_ACTIVE = 1;
    private static final int BIND_INACTIVE = 2;

    /** 摘要统计口径：去广告类子开关（不含总开关与工具类开关） */
    private static final String[] AD_KEYS = {
            Prefs.KEY_ENABLE_DEVICE_RED_DOT,
            Prefs.KEY_ENABLE_HEALTH_BANNER,
            Prefs.KEY_ENABLE_MINE_VIP,
            Prefs.KEY_ENABLE_MINE_DOCTOR,
            Prefs.KEY_ENABLE_SPORT_BANNER,
            Prefs.KEY_ENABLE_SPORT_CARDS,
            Prefs.KEY_ENABLE_SPLASH,
            Prefs.KEY_ENABLE_APP_UPDATE,
            Prefs.KEY_ENABLE_HEALTH_CONSULT,
            Prefs.KEY_ENABLE_SLEEP_CARDS,
            Prefs.KEY_ENABLE_WEIGHT_PLAN,
            Prefs.KEY_ENABLE_VIP_POPUP,
    };

    /** 置灰范围：受总开关影响的开关（去广告类 + 表盘导出） */
    private static final Set<String> DIMMED_KEYS = new LinkedHashSet<>();

    static {
        DIMMED_KEYS.addAll(Arrays.asList(AD_KEYS));
        DIMMED_KEYS.add(Prefs.KEY_ENABLE_FACE_EXPORT);
    }

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Map<String, PillSwitch> mSwitches = new LinkedHashMap<>();
    private final Map<String, View> mRows = new LinkedHashMap<>();
    private final List<GroupCounter> mGroupCounters = new ArrayList<>();

    private volatile XposedService mService;
    private volatile SharedPreferences mRemotePrefs;

    private Palette mPalette;
    private boolean mBindingDefaults;
    private int mBindState = BIND_CONNECTING;
    private int mLastHeroBgColor;

    private View mStatusDot;
    private TextView mStatusLabel;
    private LinearLayout mHeroCard;
    private TextView mHeroTitle;
    private TextView mHeroCount;
    private TextView mHeroHint;
    private TextView mExportPathView;

    private final Runnable mBindTimeoutTask = () -> {
        if (mBindState == BIND_CONNECTING) {
            mBindState = BIND_INACTIVE;
            updateSummary();
        }
    };

    // ===================== 生命周期 =====================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mPalette = Palette.resolve(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        scroll.setBackgroundColor(mPalette.bg);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setClipToPadding(false);
        root.setPadding(dp(18), dp(20), dp(18), dp(36));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(buildHeader());
        root.addView(buildHeroCard(), cardMargins(dp(14)));

        addGroup(root, "开屏与弹窗", new String[][]{
                {"开屏广告", Prefs.KEY_ENABLE_SPLASH},
                {"应用更新弹窗", Prefs.KEY_ENABLE_APP_UPDATE},
                {"会员推广弹窗", Prefs.KEY_ENABLE_VIP_POPUP},
        }, null);
        addGroup(root, "健康页", new String[][]{
                {"推广横幅（好物精选/运营轮播）", Prefs.KEY_ENABLE_HEALTH_BANNER},
        }, null);
        addGroup(root, "我的页", new String[][]{
                {"我的界面 VIP 会员卡", Prefs.KEY_ENABLE_MINE_VIP},
                {"我的界面健康问诊卡", Prefs.KEY_ENABLE_MINE_DOCTOR},
        }, null);
        addGroup(root, "运动页", new String[][]{
                {"运动界面轮播卡片", Prefs.KEY_ENABLE_SPORT_BANNER},
                {"运动界面运营卡片（训练指标以下）", Prefs.KEY_ENABLE_SPORT_CARDS},
        }, null);
        addGroup(root, "设备页", new String[][]{
                {"设备红点（底部tab/系统设置入口）", Prefs.KEY_ENABLE_DEVICE_RED_DOT},
                {"勿扰同步（手机 ↔ 手环，需授勿扰权限）", Prefs.KEY_ENABLE_DND_SYNC},
        }, null);
        addGroup(root, "健康详情页", new String[][]{
                {"健康问诊卡片（睡眠/心率/血氧/压力）", Prefs.KEY_ENABLE_HEALTH_CONSULT},
                {"睡眠界面研究/改善卡片", Prefs.KEY_ENABLE_SLEEP_CARDS},
                {"个性化减重方案栏（体重页）", Prefs.KEY_ENABLE_WEIGHT_PLAN},
        }, null);
        addGroup(root, "表盘", new String[][]{
                {"表盘自动导出（实验）", Prefs.KEY_ENABLE_FACE_EXPORT},
        }, this::addExportLocationRow);
        addGroup(root, "其他", new String[][]{
                {"反 hook 检测", Prefs.KEY_ENABLE_ANTI_DETECT},
                {"调试日志", Prefs.KEY_DEBUG_LOG},
                {"隐藏桌面图标", Prefs.KEY_HIDE_ICON},
        }, null);

        root.addView(buildFooterLink());

        setContentView(scroll);
        setupEdgeToEdge(root);
        updateSummary();
    }

    @Override
    protected void onStart() {
        super.onStart();
        mMainHandler.removeCallbacks(mBindTimeoutTask);
        if (mBindState != BIND_ACTIVE) {
            mBindState = BIND_CONNECTING;
            updateSummary();
            mMainHandler.postDelayed(mBindTimeoutTask, BIND_TIMEOUT_MS);
        }
        ((MiFitnessApp) getApplication()).addServiceStateListener(this, true);
    }

    @Override
    protected void onStop() {
        mMainHandler.removeCallbacks(mBindTimeoutTask);
        ((MiFitnessApp) getApplication()).removeServiceStateListener(this);
        super.onStop();
    }

    @Override
    public void onServiceBind(XposedService service) {
        mService = service;
        mRemotePrefs = service.getRemotePreferences(Prefs.GROUP);
        runOnUiThread(() -> {
            mMainHandler.removeCallbacks(mBindTimeoutTask);
            SharedPreferences sp = remotePrefs();
            if (sp == null) {
                return;
            }
            mBindingDefaults = true;
            for (Map.Entry<String, PillSwitch> entry : mSwitches.entrySet()) {
                String key = entry.getKey();
                boolean checked;
                if (Prefs.KEY_HIDE_ICON.equals(key)) {
                    checked = !isLauncherIconEnabled();
                } else if (Prefs.KEY_ENABLE_FACE_EXPORT.equals(key)
                        || Prefs.KEY_ENABLE_DND_SYNC.equals(key)) {
                    checked = sp.getBoolean(key, false);
                } else {
                    checked = sp.getBoolean(key, true);
                }
                entry.getValue().setChecked(checked, false);
            }
            mBindingDefaults = false;
            mBindState = BIND_ACTIVE;
            if (mExportPathView != null) {
                mExportPathView.setText(currentExportPath());
            }
            updateSummary();
        });
    }

    @Override
    public void onServiceDied(XposedService service) {
        mService = null;
        mRemotePrefs = null;
        runOnUiThread(() -> {
            mBindState = BIND_INACTIVE;
            updateSummary();
        });
    }

    // ===================== Edge-to-Edge =====================

    private void setupEdgeToEdge(View root) {
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            w.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController wic = w.getInsetsController();
            if (wic != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                wic.setSystemBarsAppearance(mPalette.dark ? 0 : mask, mask);
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (!mPalette.dark) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            w.getDecorView().setSystemUiVisibility(flags);
        }

        final int hPad = dp(18);
        final int topBase = dp(20);
        final int bottomBase = dp(36);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
                top = sys.top;
                bottom = sys.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(hPad, topBase + top, hPad, bottomBase + bottom);
            return insets;
        });
        root.requestApplyInsets();
    }

    // ===================== 顶部标题与主控 Hero 卡片 =====================

    private View buildHeader() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(2), 0, dp(2), dp(16));

        TextView title = new TextView(this);
        title.setText("米健无尘");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setLetterSpacing(-0.02f);
        title.setTextColor(mPalette.textPrimary);
        box.addView(title);

        LinearLayout badges = new LinearLayout(this);
        badges.setOrientation(LinearLayout.HORIZONTAL);
        badges.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(8);
        box.addView(badges, blp);

        TextView verPill = new TextView(this);
        verPill.setText("v" + getVersionName());
        verPill.setTextSize(12);
        verPill.setTypeface(Typeface.DEFAULT_BOLD);
        verPill.setTextColor(mPalette.textSecondary);
        verPill.setPadding(dp(10), dp(4), dp(10), dp(4));
        verPill.setBackground(pillDrawable(mPalette.pillBg));
        badges.addView(verPill);

        LinearLayout statusPill = new LinearLayout(this);
        statusPill.setOrientation(LinearLayout.HORIZONTAL);
        statusPill.setGravity(Gravity.CENTER_VERTICAL);
        statusPill.setPadding(dp(10), dp(4), dp(10), dp(4));
        statusPill.setBackground(pillDrawable(mPalette.pillBg));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(8);
        badges.addView(statusPill, slp);

        mStatusDot = new View(this);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dlp.rightMargin = dp(6);
        statusPill.addView(mStatusDot, dlp);

        mStatusLabel = new TextView(this);
        mStatusLabel.setTextSize(12);
        mStatusLabel.setTypeface(Typeface.DEFAULT_BOLD);
        statusPill.addView(mStatusLabel);

        return box;
    }

    private void applyStatusBadge() {
        if (mStatusDot == null || mStatusLabel == null) {
            return;
        }
        int color;
        String text;
        if (mBindState == BIND_ACTIVE) {
            color = mPalette.statusGreen;
            text = "已激活";
        } else if (mBindState == BIND_CONNECTING) {
            color = mPalette.statusNeutral;
            text = "连接中";
        } else {
            color = mPalette.statusAmber;
            text = "未激活";
        }
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(color);
        mStatusDot.setBackground(dot);
        mStatusLabel.setText(text);
        mStatusLabel.setTextColor(color);
    }

    private View buildHeroCard() {
        mHeroCard = new LinearLayout(this);
        mHeroCard.setOrientation(LinearLayout.VERTICAL);
        mHeroCard.setPadding(dp(20), dp(18), dp(20), dp(16));
        mLastHeroBgColor = mPalette.heroOffBg;
        mHeroCard.setBackground(rippleCard(mLastHeroBgColor, dp(22)));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mHeroTitle = new TextView(this);
        mHeroTitle.setTextSize(18);
        mHeroTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mHeroTitle.setText("正在读取设置…");
        texts.addView(mHeroTitle);

        mHeroCount = new TextView(this);
        mHeroCount.setTextSize(13);
        mHeroCount.setPadding(0, dp(3), 0, 0);
        mHeroCount.setText("等待连接 LSPosed 框架服务");
        texts.addView(mHeroCount);

        topRow.addView(texts);

        PillSwitch masterSwitch = new PillSwitch(this, mPalette);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.leftMargin = dp(12);
        topRow.addView(masterSwitch, swLp);
        mHeroCard.addView(topRow);

        mHeroHint = new TextView(this);
        mHeroHint.setTextSize(12);
        mHeroHint.setPadding(0, dp(10), 0, 0);
        mHeroHint.setText("修改免重启实时生效 · 勿扰同步 / 调试日志 / 隐藏图标不受总开关影响");
        mHeroCard.addView(mHeroHint);

        bindSwitch(Prefs.KEY_ENABLE_ALL, masterSwitch, mHeroCard);
        return mHeroCard;
    }

    // ===================== 分组卡片与开关行 =====================

    private interface ExtraRows {
        void add(LinearLayout container);
    }

    private void addGroup(LinearLayout root, String groupTitle, String[][] items, ExtraRows extraRows) {
        SharedPreferences ui = getSharedPreferences(UI_PREFS, MODE_PRIVATE);
        String collapseKey = "collapsed_" + groupTitle;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundedRect(mPalette.card, dp(20)));
        card.setClipToOutline(true);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(dp(52));
        header.setPadding(dp(18), dp(12), dp(16), dp(12));
        header.setBackground(rippleMask());

        TextView tvTitle = new TextView(this);
        tvTitle.setText(groupTitle);
        tvTitle.setTextSize(14);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(mPalette.textSecondary);
        tvTitle.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(tvTitle);

        TextView countBadge = new TextView(this);
        countBadge.setTextSize(11);
        countBadge.setTypeface(Typeface.DEFAULT_BOLD);
        countBadge.setTextColor(mPalette.textSecondary);
        countBadge.setPadding(dp(8), dp(2), dp(8), dp(2));
        countBadge.setBackground(pillDrawable(mPalette.pillBg));
        header.addView(countBadge);

        TextView chevron = new TextView(this);
        chevron.setText("▾");
        chevron.setTextSize(14);
        chevron.setTextColor(mPalette.textSecondary);
        chevron.setPadding(dp(8), 0, dp(2), 0);
        header.addView(chevron);
        card.addView(header);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        String[] groupKeys = new String[items.length];
        for (int i = 0; i < items.length; i++) {
            groupKeys[i] = items[i][1];
            addRow(container, items[i][0], items[i][1], i > 0);
        }
        if (extraRows != null) {
            extraRows.add(container);
        }
        card.addView(container);

        mGroupCounters.add(new GroupCounter(countBadge, groupKeys));

        boolean collapsed = ui.getBoolean(collapseKey, false);
        container.setVisibility(collapsed ? View.GONE : View.VISIBLE);
        chevron.setRotation(collapsed ? -90f : 0f);

        header.setClickable(true);
        header.setOnClickListener(v -> {
            boolean nextCollapsed = container.getVisibility() == View.VISIBLE;
            container.setVisibility(nextCollapsed ? View.GONE : View.VISIBLE);
            chevron.animate().rotation(nextCollapsed ? -90f : 0f).setDuration(180L).start();
            getSharedPreferences(UI_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(collapseKey, nextCollapsed).apply();
        });

        root.addView(card, cardMargins(dp(14)));
    }

    private void addRow(LinearLayout container, String label, String key, boolean withTopDivider) {
        if (withTopDivider) {
            addInsetDivider(container);
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(54));
        row.setPadding(dp(18), dp(12), dp(18), dp(12));
        row.setBackground(rippleMask());

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(15);
        tv.setTextColor(mPalette.textPrimary);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);

        PillSwitch sw = new PillSwitch(this, mPalette);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.leftMargin = dp(12);
        row.addView(sw, swLp);

        container.addView(row);
        bindSwitch(key, sw, row);
    }

    private void bindSwitch(String key, PillSwitch sw, View clickableRow) {
        mSwitches.put(key, sw);
        mRows.put(key, clickableRow);

        clickableRow.setClickable(true);
        clickableRow.setOnClickListener(v -> {
            if (sw.isEnabled()) {
                sw.toggle();
            }
        });

        sw.setOnCheckedChangeListener((button, isChecked) -> {
            if (mBindingDefaults) {
                return;
            }
            SharedPreferences sp = remotePrefs();
            if (sp != null) {
                sp.edit().putBoolean(key, isChecked).apply();
            }
            if (Prefs.KEY_HIDE_ICON.equals(key)) {
                applyLauncherIcon(!isChecked);
            }
            if (Prefs.KEY_ENABLE_FACE_EXPORT.equals(key) && isChecked) {
                showFaceExportNotice();
            }
            updateSummary();
        });
    }

    private void addInsetDivider(LinearLayout container) {
        View divider = new View(this);
        divider.setBackgroundColor(mPalette.divider);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.5f)));
        dlp.leftMargin = dp(18);
        dlp.rightMargin = dp(18);
        container.addView(divider, dlp);
    }

    private void addExportLocationRow(LinearLayout container) {
        addInsetDivider(container);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(54));
        row.setPadding(dp(18), dp(12), dp(18), dp(12));
        row.setBackground(rippleMask());

        TextView tv = new TextView(this);
        tv.setText("导出位置");
        tv.setTextSize(15);
        tv.setTextColor(mPalette.textPrimary);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(tv);

        TextView value = new TextView(this);
        value.setTextSize(13);
        value.setTextColor(mPalette.textSecondary);
        value.setText(currentExportPath());
        row.addView(value);
        mExportPathView = value;

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(17);
        arrow.setTextColor(mPalette.textSecondary);
        arrow.setPadding(dp(6), 0, 0, 0);
        row.addView(arrow);

        row.setClickable(true);
        row.setOnClickListener(v -> showExportPathDialog());
        container.addView(row);
    }

    private View buildFooterLink() {
        TextView link = new TextView(this);
        link.setText("GitHub · ihpwhath/MiFitnessPure  ↗");
        link.setTextSize(13);
        link.setTextColor(mPalette.textSecondary);
        link.setGravity(Gravity.CENTER);
        link.setMinimumHeight(dp(44));
        link.setPadding(dp(16), dp(10), dp(16), dp(10));
        link.setBackground(rippleCard(mPalette.pillBg, dp(999)));
        link.setClickable(true);
        link.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)));
            } catch (Throwable t) {
                Toast.makeText(this, "无法打开浏览器", Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.topMargin = dp(4);
        link.setLayoutParams(lp);
        return link;
    }

    // ===================== 状态同步与摘要刷新 =====================

    private void updateSummary() {
        applyStatusBadge();

        PillSwitch master = mSwitches.get(Prefs.KEY_ENABLE_ALL);
        boolean masterOn = master == null || master.isChecked();

        int adOn = 0;
        for (String k : AD_KEYS) {
            PillSwitch s = mSwitches.get(k);
            if (s != null && s.isChecked()) {
                adOn++;
            }
        }

        if (mHeroCard != null) {
            boolean activeOn = mBindState == BIND_ACTIVE && masterOn;
            int targetBg = activeOn ? mPalette.heroOnBg : mPalette.heroOffBg;
            if (targetBg != mLastHeroBgColor) {
                mLastHeroBgColor = targetBg;
                mHeroCard.setBackground(rippleCard(targetBg, dp(22)));
            }
            mHeroTitle.setTextColor(activeOn ? mPalette.heroOnText : mPalette.textPrimary);
            mHeroCount.setTextColor(activeOn ? mPalette.heroOnSub : mPalette.textSecondary);
            mHeroHint.setTextColor(activeOn ? mPalette.heroOnSub : mPalette.textSecondary);
            if (mBindState == BIND_CONNECTING) {
                mHeroTitle.setText("正在读取设置…");
                mHeroCount.setText("等待连接 LSPosed 框架服务");
            } else if (mBindState == BIND_INACTIVE) {
                mHeroTitle.setText("模块未激活");
                mHeroCount.setText("请在 LSPosed 中启用本模块并勾选运动健康");
            } else if (masterOn) {
                mHeroTitle.setText("防护已开启");
                mHeroCount.setText("已启用 " + adOn + " / " + AD_KEYS.length + " 项广告清理");
            } else {
                mHeroTitle.setText("防护已停用");
                mHeroCount.setText("总开关已关闭（独立功能不受影响）");
            }
        }

        boolean itemsEnabled = mBindState != BIND_ACTIVE || masterOn;
        for (String k : DIMMED_KEYS) {
            PillSwitch s = mSwitches.get(k);
            View row = mRows.get(k);
            if (s != null) {
                s.setEnabled(itemsEnabled);
            }
            if (row != null) {
                row.setEnabled(itemsEnabled);
                row.setAlpha(itemsEnabled ? 1f : 0.42f);
            }
        }

        for (GroupCounter gc : mGroupCounters) {
            int on = 0;
            for (String k : gc.keys) {
                PillSwitch s = mSwitches.get(k);
                if (s != null && s.isChecked()) {
                    on++;
                }
            }
            gc.badge.setText(on + "/" + gc.keys.length);
        }
    }

    // ===================== 表盘导出路径配置 =====================

    private SharedPreferences remotePrefs() {
        SharedPreferences sp = mRemotePrefs;
        XposedService svc = mService;
        if (sp == null && svc != null) {
            sp = svc.getRemotePreferences(Prefs.GROUP);
            mRemotePrefs = sp;
        }
        return sp;
    }

    private String currentExportPath() {
        SharedPreferences sp = remotePrefs();
        if (sp == null) {
            return DEFAULT_EXPORT_PATH;
        }
        String v = sp.getString(Prefs.KEY_EXPORT_PATH, DEFAULT_EXPORT_PATH);
        return (v == null || v.trim().isEmpty()) ? DEFAULT_EXPORT_PATH : v.trim();
    }

    private void showExportPathDialog() {
        EditText input = new EditText(this);
        input.setText(currentExportPath());
        input.setSelection(input.getText().length());
        input.setHint("例如 Download/表盘导出");
        input.setSingleLine(true);

        int pad = dp(20);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(pad, dp(8), pad, 0);
        box.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this)
                .setTitle("表盘导出位置")
                .setMessage("相对内部存储的路径，首级目录只能是 Download 或 Documents，可多级、可中文。\n"
                        + "例：Download/表盘导出、Documents/2026/表盘\n"
                        + "（免权限：走系统媒体库写入；其他首级目录会自动回退 Download）")
                .setView(box)
                .setPositiveButton("确定", (dialog, which) -> {
                    String oldPath = currentExportPath();
                    String newPath = normalizeExportPath(input.getText().toString());
                    if (newPath.equals(oldPath)) {
                        return;
                    }
                    saveExportPath(newPath);
                })
                .setNegativeButton("取消", null)
                .setNeutralButton("恢复默认", (dialog, which) -> saveExportPath(DEFAULT_EXPORT_PATH))
                .show();
    }

    private void saveExportPath(String newPath) {
        SharedPreferences sp = remotePrefs();
        if (sp != null) {
            sp.edit().putString(Prefs.KEY_EXPORT_PATH, newPath).apply();
        }
        if (mExportPathView != null) {
            mExportPathView.setText(newPath);
        }
        askReExport(newPath);
    }

    private void askReExport(String newPath) {
        new AlertDialog.Builder(this)
                .setTitle("重新导出？")
                .setMessage("已导出过的表盘默认不会重复导出。\n"
                        + "要把它们重新导一份到「" + newPath + "」吗？\n\n"
                        + "选「重新导出」后，下次打开运动健康“我的”页即开始。")
                .setPositiveButton("重新导出", (dialog, which) -> {
                    SharedPreferences sp = remotePrefs();
                    if (sp != null) {
                        int token = sp.getInt(Prefs.KEY_EXPORT_RESET_TOKEN, 0) + 1;
                        sp.edit().putInt(Prefs.KEY_EXPORT_RESET_TOKEN, token).apply();
                    }
                    Toast.makeText(this, "已安排重新导出，下次打开运动健康“我的”页触发",
                            Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("不用", null)
                .show();
    }

    private String normalizeExportPath(String raw) {
        if (raw == null) {
            return DEFAULT_EXPORT_PATH;
        }
        String v = raw.trim().replace("\\", "/");
        StringBuilder sb = new StringBuilder();
        for (String seg : v.split("/")) {
            String s = seg.trim();
            if (s.isEmpty() || ".".equals(s) || "..".equals(s)) {
                continue;
            }
            s = s.replaceAll("[\\\\:*?\"<>|\\x00-\\x1f]", "_");
            if (s.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(s);
        }
        String out = sb.toString();
        if (out.isEmpty()) {
            return DEFAULT_EXPORT_PATH;
        }
        String[] parts = out.split("/");
        if (!"Download".equals(parts[0]) && !"Documents".equals(parts[0])) {
            Toast.makeText(this, "首级目录只能是 Download 或 Documents，已回退为 Download",
                    Toast.LENGTH_LONG).show();
            return DEFAULT_EXPORT_PATH;
        }
        if (parts.length > 6) {
            StringBuilder trimmed = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                if (i > 0) {
                    trimmed.append('/');
                }
                trimmed.append(parts[i]);
            }
            return trimmed.toString();
        }
        return out;
    }

    private void showFaceExportNotice() {
        new AlertDialog.Builder(this)
                .setTitle("表盘自动导出（实验）")
                .setMessage("开启后，试用表盘下载完成后会自动导出：\n\n"
                        + "• 换新 ID（12→19 前缀，等长替换）\n"
                        + "• 以“中文名_新ID.bin”存到 Download/ 目录\n"
                        + "• 可用第三方软件（如 AstroBox）导入手环\n"
                        + "• 导出 ID 自动防删除保护，同步不再被清掉\n"
                        + "• 已导出缓存下次扫描自动清理\n\n"
                        + "使用步骤：\n"
                        + "1. 保持本开关开启并在运动健康试用表盘\n"
                        + "2. 打开“我的”页停留几秒触发后台扫描\n"
                        + "3. 前往导出目录导入手环")
                .setPositiveButton("知道了", null)
                .show();
    }

    // ===================== 桌面图标与版本 =====================

    private String getVersionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "?";
        } catch (Exception e) {
            return "?";
        }
    }

    private void applyLauncherIcon(boolean visible) {
        try {
            ComponentName alias = new ComponentName(
                    getPackageName(), getPackageName() + ".LauncherAlias");
            getPackageManager().setComponentEnabledSetting(alias,
                    visible
                            ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP);
            Toast.makeText(this,
                    visible ? "桌面图标已显示" : "桌面图标已隐藏（LSPosed 中仍可打开设置）",
                    Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, "图标切换失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isLauncherIconEnabled() {
        try {
            ComponentName alias = new ComponentName(
                    getPackageName(), getPackageName() + ".LauncherAlias");
            int state = getPackageManager().getComponentEnabledSetting(alias);
            return state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    && state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER;
        } catch (Throwable t) {
            return true;
        }
    }

    // ===================== 样式辅助 =====================

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private LinearLayout.LayoutParams cardMargins(int bottomMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = bottomMargin;
        return lp;
    }

    private GradientDrawable roundedRect(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(radiusPx);
        d.setColor(color);
        return d;
    }

    private GradientDrawable pillDrawable(int color) {
        return roundedRect(color, dp(999));
    }

    private RippleDrawable rippleCard(int fillColor, float radiusPx) {
        return new RippleDrawable(
                ColorStateList.valueOf(mPalette.ripple),
                roundedRect(fillColor, radiusPx),
                roundedRect(Color.WHITE, radiusPx));
    }

    private RippleDrawable rippleMask() {
        return new RippleDrawable(
                ColorStateList.valueOf(mPalette.ripple),
                null,
                roundedRect(Color.WHITE, 0f));
    }

    private static final class GroupCounter {
        final TextView badge;
        final String[] keys;

        GroupCounter(TextView badge, String[] keys) {
            this.badge = badge;
            this.keys = keys;
        }
    }

    // ===================== Material You 3 / HyperOS 动态配色 =====================

    private static final class Palette {
        final boolean dark;
        final int bg;
        final int card;
        final int accent;
        final int heroOnBg;
        final int heroOffBg;
        final int heroOnText;
        final int heroOnSub;
        final int textPrimary;
        final int textSecondary;
        final int divider;
        final int pillBg;
        final int trackOff;
        final int thumbOff;
        final int thumbOn;
        final int ripple;
        final int statusGreen;
        final int statusAmber;
        final int statusNeutral;

        private Palette(boolean dark, int bg, int card, int accent,
                        int heroOnBg, int heroOffBg, int heroOnText, int heroOnSub,
                        int textPrimary, int textSecondary, int divider, int pillBg,
                        int trackOff, int thumbOff, int thumbOn, int ripple) {
            this.dark = dark;
            this.bg = bg;
            this.card = card;
            this.accent = accent;
            this.heroOnBg = heroOnBg;
            this.heroOffBg = heroOffBg;
            this.heroOnText = heroOnText;
            this.heroOnSub = heroOnSub;
            this.textPrimary = textPrimary;
            this.textSecondary = textSecondary;
            this.divider = divider;
            this.pillBg = pillBg;
            this.trackOff = trackOff;
            this.thumbOff = thumbOff;
            this.thumbOn = thumbOn;
            this.ripple = ripple;
            this.statusGreen = dark ? 0xFF4ADE80 : 0xFF16A34A;
            this.statusAmber = dark ? 0xFFFBBF24 : 0xFFD97706;
            this.statusNeutral = textSecondary;
        }

        static Palette resolve(Context ctx) {
            boolean dark = (ctx.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            if (Build.VERSION.SDK_INT >= 31) {
                if (dark) {
                    return new Palette(
                            true,
                            ctx.getColor(android.R.color.system_neutral1_900),
                            ctx.getColor(android.R.color.system_neutral1_800),
                            ctx.getColor(android.R.color.system_accent1_300),
                            ctx.getColor(android.R.color.system_accent1_800),
                            ctx.getColor(android.R.color.system_neutral1_800),
                            ctx.getColor(android.R.color.system_accent1_50),
                            ctx.getColor(android.R.color.system_accent1_200),
                            ctx.getColor(android.R.color.system_neutral1_50),
                            ctx.getColor(android.R.color.system_neutral1_400),
                            ctx.getColor(android.R.color.system_neutral1_700),
                            ctx.getColor(android.R.color.system_neutral1_700),
                            ctx.getColor(android.R.color.system_neutral1_600),
                            ctx.getColor(android.R.color.system_neutral1_200),
                            ctx.getColor(android.R.color.system_accent1_900),
                            0x22FFFFFF);
                }
                return new Palette(
                        false,
                        ctx.getColor(android.R.color.system_neutral1_50),
                        ctx.getColor(android.R.color.system_neutral1_0),
                        ctx.getColor(android.R.color.system_accent1_600),
                        ctx.getColor(android.R.color.system_accent1_100),
                        ctx.getColor(android.R.color.system_neutral1_100),
                        ctx.getColor(android.R.color.system_accent1_900),
                        ctx.getColor(android.R.color.system_accent1_700),
                        ctx.getColor(android.R.color.system_neutral1_900),
                        ctx.getColor(android.R.color.system_neutral1_600),
                        ctx.getColor(android.R.color.system_neutral1_200),
                        ctx.getColor(android.R.color.system_neutral1_100),
                        ctx.getColor(android.R.color.system_neutral1_300),
                        ctx.getColor(android.R.color.system_neutral1_0),
                        Color.WHITE,
                        0x18000000);
            }
            if (dark) {
                return new Palette(true,
                        0xFF0F1115, 0xFF1A1D24, 0xFF6EA8FE,
                        0xFF1A2B45, 0xFF1A1D24, 0xFFEAF2FF, 0xFFA3C2F0,
                        0xFFF3F4F6, 0xFF9CA3AF, 0xFF282C35, 0xFF262A34,
                        0xFF3E4452, 0xFFD1D5DB, 0xFF0A2E5C, 0x22FFFFFF);
            }
            return new Palette(false,
                    0xFFF5F6F8, 0xFFFFFFFF, 0xFF0D6EFD,
                    0xFFE8F1FF, 0xFFECEEF2, 0xFF0A2E5C, 0xFF3A5A8C,
                    0xFF14171A, 0xFF6B7280, 0xFFE8EAEE, 0xFFEDF0F5,
                    0xFFD0D5DD, 0xFFFFFFFF, Color.WHITE, 0x16000000);
        }
    }

    // ===================== 轻量矢量动画胶囊开关（纯 Canvas，0 位图） =====================

    private static final class PillSwitch extends View {

        interface OnCheckedChangeListener {
            void onCheckedChanged(PillSwitch sw, boolean isChecked);
        }

        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mTrackRect = new RectF();
        private final int mWidthPx;
        private final int mHeightPx;
        private final int mTrackOn;
        private final int mTrackOff;
        private final int mThumbOff;
        private final int mThumbOn;

        private boolean mChecked;
        private float mProgress;
        private ValueAnimator mAnim;
        private OnCheckedChangeListener mListener;

        PillSwitch(Context ctx, Palette p) {
            super(ctx);
            float d = ctx.getResources().getDisplayMetrics().density;
            mWidthPx = (int) (48f * d + 0.5f);
            mHeightPx = (int) (28f * d + 0.5f);
            mTrackOn = p.accent;
            mTrackOff = p.trackOff;
            mThumbOff = p.thumbOff;
            mThumbOn = p.thumbOn;
            setClickable(true);
            setOnClickListener(v -> toggle());
        }

        void setOnCheckedChangeListener(OnCheckedChangeListener l) {
            mListener = l;
        }

        boolean isChecked() {
            return mChecked;
        }

        void toggle() {
            if (isEnabled()) {
                setChecked(!mChecked, true);
            }
        }

        void setChecked(boolean checked, boolean animate) {
            if (mChecked == checked) {
                if (!animate) {
                    mProgress = checked ? 1f : 0f;
                    invalidate();
                }
                return;
            }
            mChecked = checked;
            if (mAnim != null) {
                mAnim.cancel();
            }
            float target = checked ? 1f : 0f;
            if (animate) {
                mAnim = ValueAnimator.ofFloat(mProgress, target);
                mAnim.setDuration(180L);
                mAnim.setInterpolator(new DecelerateInterpolator());
                mAnim.addUpdateListener(a -> {
                    mProgress = (Float) a.getAnimatedValue();
                    invalidate();
                });
                mAnim.start();
            } else {
                mProgress = target;
                invalidate();
            }
            if (mListener != null) {
                mListener.onCheckedChanged(this, checked);
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            if (mAnim != null) {
                mAnim.cancel();
            }
            super.onDetachedFromWindow();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(mWidthPx, mHeightPx);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = h * 0.5f;

            mTrackRect.set(0f, 0f, w, h);
            mPaint.setColor(blendColor(mTrackOff, mTrackOn, mProgress));
            canvas.drawRoundRect(mTrackRect, r, r, mPaint);

            float inset = h * 0.13f;
            float thumbR = r - inset;
            float cx = r + (w - h) * mProgress;
            mPaint.setColor(blendColor(mThumbOff, mThumbOn, mProgress));
            canvas.drawCircle(cx, r, thumbR, mPaint);
        }

        private static int blendColor(int from, int to, float ratio) {
            float inv = 1f - ratio;
            int a = (int) (Color.alpha(from) * inv + Color.alpha(to) * ratio + 0.5f);
            int r = (int) (Color.red(from) * inv + Color.red(to) * ratio + 0.5f);
            int g = (int) (Color.green(from) * inv + Color.green(to) * ratio + 0.5f);
            int b = (int) (Color.blue(from) * inv + Color.blue(to) * ratio + 0.5f);
            return Color.argb(a, r, g, b);
        }
    }
}

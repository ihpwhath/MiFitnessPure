package io.github.hao1196561270.mifitnessadaway;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.AdapterView;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;

/**
 * MiFitnessAdAway - libxposed API 102 入口。
 *
 * 生命周期（libxposed 现代 API）：
 * - onModuleLoaded: 模块加载进目标进程（每个进程一次）
 * - onPackageLoaded: 目标包加载（classloader 就绪前）
 * - onPackageReady: 目标包 classloader 就绪（在此安装首屏关键 hooks，非首屏 hooks 延迟至 IdleHandler）
 *
 * 开关：设置页通过 libxposed RemotePreferences 写入，框架自动同步到本进程；
 * 本模块维护 volatile int mFlags 位掩码快照并监听变更，热路径 ~1ns 无锁门控，改完即生效。
 */
public class AdAwayModule extends XposedModule {

    public static final String TAG = "MiFitnessAdAway";

    /** 共享主线程 Handler，避免反复创建 Handler 实例 */
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    /** View.setTag 合法高位资源 ID 常量（package byte 0x5a >= 2，避开 0x01/0x7e/0x7f 命名空间） */
    private static final int TAG_HANDLED = 0x5a7a0001;
    private static final int TAG_SCROLL_DISABLED = 0x5a7a0002;
    private static final int TAG_WATCHER = 0x5a7a0003;

    // ===================== 位掩码开关快照（P2） =====================

    private static final int FLAG_ALL = 1 << 0;
    private static final int FLAG_MINE_VIP = 1 << 1;
    private static final int FLAG_MINE_DOCTOR = 1 << 2;
    private static final int FLAG_SPORT_BANNER = 1 << 3;
    private static final int FLAG_SPORT_CARDS = 1 << 4;
    private static final int FLAG_HEALTH_CONSULT = 1 << 5;
    private static final int FLAG_SLEEP_CARDS = 1 << 6;
    private static final int FLAG_DEVICE_RED_DOT = 1 << 7;
    private static final int FLAG_FACE_EXPORT = 1 << 8;
    private static final int FLAG_SPLASH = 1 << 9;
    private static final int FLAG_APP_UPDATE = 1 << 10;
    private static final int FLAG_WEIGHT_PLAN = 1 << 11;
    private static final int FLAG_VIP_POPUP = 1 << 12;
    private static final int FLAG_DND_SYNC = 1 << 13;
    private static final int FLAG_ANTI_DETECT = 1 << 14;
    private static final int FLAG_DEBUG_LOG = 1 << 15;
    private static final int FLAG_HEALTH_BANNER = 1 << 16;

    /** 默认位掩码：除实验/独立开关（表盘导出、勿扰同步）外全部开启 */
    private static final int DEFAULT_FLAGS =
            FLAG_ALL | FLAG_MINE_VIP | FLAG_MINE_DOCTOR | FLAG_SPORT_BANNER | FLAG_SPORT_CARDS
                    | FLAG_HEALTH_CONSULT | FLAG_SLEEP_CARDS | FLAG_DEVICE_RED_DOT | FLAG_SPLASH
                    | FLAG_APP_UPDATE | FLAG_WEIGHT_PLAN | FLAG_VIP_POPUP | FLAG_ANTI_DETECT
                    | FLAG_DEBUG_LOG | FLAG_HEALTH_BANNER;

    private volatile int mFlags = DEFAULT_FLAGS;
    private SharedPreferences mPrefs;
    private String mProcessName;

    /** 强引用持有 listener，防止 SharedPreferences 内部 WeakHashMap 提前回收 */
    private final SharedPreferences.OnSharedPreferenceChangeListener mPrefsListener =
            (prefs, key) -> reloadFlags();

    /** 缓存目标进程 Application Context（消除反复反射 ActivityThread） */
    private volatile Context mAppContext;

    /** 两阶段安装控制 */
    private final AtomicBoolean mPhase2Installed = new AtomicBoolean(false);
    private final AtomicBoolean mPhase2PostScheduled = new AtomicBoolean(false);
    private volatile boolean mRnBannerHookInstalled;
    private volatile ClassLoader mTargetClassLoader;
    private Map<String, Class<?>> mInstallClassCache;

    // ===================== 预缓存反射句柄与单例（P2） =====================

    private volatile Method mFragmentGetView;
    private volatile Method mFragmentGetArguments;
    private volatile Method mSetScrollEnabled;
    private volatile Method mFunction0Invoke;
    private volatile Method mFunction1Invoke;
    private volatile Method mNetworkingGetEventEmitter;
    private volatile Method mEventEmitterEmit;
    private volatile Method mArgumentsCreateArray;
    private volatile Method mWritableArrayPushInt;
    private volatile Method mWritableArrayPushString;
    private volatile androidx.lifecycle.MutableLiveData<Object> mEmptyLiveData;

    /** DND 观察者补挂所需的类引用（initialize=false，在 FitnessApp.onCreate 后使用） */
    private volatile Class<?> mZenUtilsClass;
    private volatile Class<?> mZenSyncHelperClass;

    private static boolean isTargetPackage(String pkg) {
        return "com.mi.health".equals(pkg) || "com.xiaomi.wearable".equals(pkg);
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        mProcessName = param.getProcessName();
        mPrefs = getRemotePreferences(Prefs.GROUP);
        reloadFlags();
        if (mPrefs != null) {
            try {
                mPrefs.registerOnSharedPreferenceChangeListener(mPrefsListener);
            } catch (Throwable t) {
                log(Log.WARN, TAG, "register pref listener failed: " + t.getMessage());
            }
        }
        log(Log.INFO, TAG, "module loaded, process=" + mProcessName +
                ", api=" + getApiVersion() + ", framework=" + getFrameworkName());
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        if (!isTargetPackage(param.getPackageName())) {
            detach();
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        if (!isTargetPackage(pkg)) {
            return;
        }
        long startNs = SystemClock.elapsedRealtimeNanos();
        ClassLoader cl = param.getClassLoader();
        mTargetClassLoader = cl;

        boolean isMainProcess = mProcessName == null || mProcessName.isEmpty() || pkg.equals(mProcessName);
        if (!isMainProcess) {
            // 子进程（:push / :widgetProvider / :remote 等）跳过全部 UI/RN/弹窗 Hook，仅按需保留反检测
            if (isEnabled(FLAG_ANTI_DETECT)) {
                Map<String, Class<?>> subCache = new HashMap<>(2);
                try {
                    hookSensorHelper(cl, subCache);
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "sub-process anti-detect hook failed", t);
                }
            }
            if (debugLog()) {
                log(Log.INFO, TAG, "sub-process " + mProcessName + ": skipped UI/RN hooks");
            }
            return;
        }

        try {
            mInstallClassCache = new HashMap<>(48);
            installPhase1Hooks(cl, mInstallClassCache);
            // 非 MainActivity 启动场景（如深链/Splash）下的最终保底
            MAIN_HANDLER.postDelayed(() -> installPhase2HooksOnce("boot-fallback"), 1500L);
            if (debugLog()) {
                long elapsedUs = (SystemClock.elapsedRealtimeNanos() - startNs) / 1000L;
                log(Log.INFO, TAG, "phase1 hooks installed in " + elapsedUs + "us");
            } else {
                log(Log.INFO, TAG, "phase1 hooks installed");
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "phase1 hook install failed", t);
        }
    }

    private void reloadFlags() {
        SharedPreferences p = mPrefs;
        if (p == null) {
            return;
        }
        int f = 0;
        if (p.getBoolean(Prefs.KEY_ENABLE_ALL, true)) f |= FLAG_ALL;
        if (p.getBoolean(Prefs.KEY_ENABLE_MINE_VIP, true)) f |= FLAG_MINE_VIP;
        if (p.getBoolean(Prefs.KEY_ENABLE_MINE_DOCTOR, true)) f |= FLAG_MINE_DOCTOR;
        if (p.getBoolean(Prefs.KEY_ENABLE_SPORT_BANNER, true)) f |= FLAG_SPORT_BANNER;
        if (p.getBoolean(Prefs.KEY_ENABLE_SPORT_CARDS, true)) f |= FLAG_SPORT_CARDS;
        if (p.getBoolean(Prefs.KEY_ENABLE_HEALTH_BANNER, true)) f |= FLAG_HEALTH_BANNER;
        if (p.getBoolean(Prefs.KEY_ENABLE_HEALTH_CONSULT, true)) f |= FLAG_HEALTH_CONSULT;
        if (p.getBoolean(Prefs.KEY_ENABLE_SLEEP_CARDS, true)) f |= FLAG_SLEEP_CARDS;
        if (p.getBoolean(Prefs.KEY_ENABLE_DEVICE_RED_DOT, true)) f |= FLAG_DEVICE_RED_DOT;
        if (p.getBoolean(Prefs.KEY_ENABLE_FACE_EXPORT, false)) f |= FLAG_FACE_EXPORT;
        if (p.getBoolean(Prefs.KEY_ENABLE_SPLASH, true)) f |= FLAG_SPLASH;
        if (p.getBoolean(Prefs.KEY_ENABLE_APP_UPDATE, true)) f |= FLAG_APP_UPDATE;
        if (p.getBoolean(Prefs.KEY_ENABLE_WEIGHT_PLAN, true)) f |= FLAG_WEIGHT_PLAN;
        if (p.getBoolean(Prefs.KEY_ENABLE_VIP_POPUP, true)) f |= FLAG_VIP_POPUP;
        if (p.getBoolean(Prefs.KEY_ENABLE_DND_SYNC, false)) f |= FLAG_DND_SYNC;
        if (p.getBoolean(Prefs.KEY_ENABLE_ANTI_DETECT, true)) f |= FLAG_ANTI_DETECT;
        if (p.getBoolean(Prefs.KEY_DEBUG_LOG, true)) f |= FLAG_DEBUG_LOG;
        mFlags = f;
    }

    private boolean isFlagOn(int flag) {
        return (mFlags & flag) != 0;
    }

    /** 受总开关门控的功能判断（单次位运算，~1ns） */
    private boolean isEnabled(int flag) {
        int mask = FLAG_ALL | flag;
        return (mFlags & mask) == mask;
    }

    private boolean debugLog() {
        return (mFlags & FLAG_DEBUG_LOG) != 0;
    }

    private androidx.lifecycle.MutableLiveData<Object> emptyLiveData() {
        androidx.lifecycle.MutableLiveData<Object> ld = mEmptyLiveData;
        if (ld == null) {
            ld = new androidx.lifecycle.MutableLiveData<>();
            mEmptyLiveData = ld;
        }
        return ld;
    }

    /** 统一 initialize=false + 去重查类，避免冷启动触发宿主类 <clinit> 风暴 */
    private Class<?> loadClass(ClassLoader cl, Map<String, Class<?>> cache, String name)
            throws ClassNotFoundException {
        if (cache != null) {
            Class<?> cached = cache.get(name);
            if (cached != null) {
                return cached;
            }
        }
        Class<?> cls = Class.forName(name, false, cl);
        if (cache != null) {
            cache.put(name, cls);
        }
        return cls;
    }

    /** 安装期统一包装：单个 hook 失败只记日志，不连累其他 hook。 */
    private interface HookInstall {
        void install() throws Throwable;
    }

    private void tryHook(String what, HookInstall install) {
        try {
            install.install();
            log(Log.INFO, TAG, "hooked: " + what);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook failed: " + what, t);
        }
    }

    // ===================== 零分配文本与标签工具（P0） =====================

    private static boolean isHandled(View v) {
        return Boolean.TRUE.equals(v.getTag(TAG_HANDLED));
    }

    private static void markHandled(View v) {
        v.setTag(TAG_HANDLED, Boolean.TRUE);
    }

    /** 零分配 CharSequence 子串匹配（避免对 RN Spannable 反复 .toString() 分配 String） */
    private static boolean csContains(CharSequence cs, String needle) {
        if (cs == null) {
            return false;
        }
        int nLen = needle.length();
        int cLen = cs.length();
        if (nLen == 0) {
            return true;
        }
        if (cLen < nLen) {
            return false;
        }
        char first = needle.charAt(0);
        int max = cLen - nLen;
        for (int i = 0; i <= max; i++) {
            if (cs.charAt(i) != first) {
                continue;
            }
            int j = 1;
            while (j < nLen && cs.charAt(i + j) == needle.charAt(j)) {
                j++;
            }
            if (j == nLen) {
                return true;
            }
        }
        return false;
    }

    private static boolean csEquals(CharSequence cs, String target) {
        if (cs == null) {
            return false;
        }
        int len = target.length();
        if (cs.length() != len) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            if (cs.charAt(i) != target.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static String previewText(CharSequence cs) {
        if (cs == null) {
            return "";
        }
        int len = Math.min(20, cs.length());
        return cs.subSequence(0, len).toString();
    }

    // ===================== 事件驱动防抖视图监听（P0） =====================

    /** 扫描返回值：未命中 / 命中但继续短收敛窗口（防漏同页晚到卡片） / 已彻底完成立即停扫 */
    private static final int SCAN_MISS = 0;
    private static final int SCAN_HIT_CONTINUE = 1;
    private static final int SCAN_DONE = 2;

    private interface ScanTask {
        int scan(View root);
    }

    private static final long DEBOUNCE_MS = 80L;
    private static final long SETTLE_AFTER_HIT_MS = 2500L;
    private static final long RN_WATCH_TIMEOUT_MS = 15000L;
    private static final long NATIVE_WATCH_TIMEOUT_MS = 8000L;
    private static final int MAX_WATCH_SCANS = 12;

    /**
     * 事件驱动 + 真正尾随防抖（80ms 起步并按连续未命中退避）+ 最大扫描次数上限 +
     * 单目标命中即停 / 多目标命中后短收敛窗口 + 超时自毁 + detach 立即注销。
     * 使用多播 OnGlobalLayoutListener 避免覆盖宿主 ViewGroup.OnHierarchyChangeListener。
     */
    private void watchView(View root, String errTag, long timeoutMs, ScanTask task) {
        if (root == null) {
            return;
        }
        Object prev = root.getTag(TAG_WATCHER);
        if (prev instanceof DebouncedViewWatcher) {
            ((DebouncedViewWatcher) prev).dispose();
        }
        DebouncedViewWatcher watcher = new DebouncedViewWatcher(root, errTag, timeoutMs, MAX_WATCH_SCANS, task);
        root.setTag(TAG_WATCHER, watcher);
        watcher.start();
    }

    private final class DebouncedViewWatcher
            implements ViewTreeObserver.OnGlobalLayoutListener, View.OnAttachStateChangeListener {

        private final WeakReference<View> mRootRef;
        private final String mErrTag;
        private final long mTimeoutMs;
        private final int mMaxScans;
        private final ScanTask mTask;
        private boolean mWasAttached;
        private boolean mHadHit;
        private int mTotalScans;
        private int mMissStreak;
        private boolean mDisposed;

        private final Runnable mScanRunnable = new Runnable() {
            @Override
            public void run() {
                if (mDisposed) {
                    return;
                }
                View r = mRootRef.get();
                if (r == null) {
                    dispose();
                    return;
                }
                if (mWasAttached && !r.isAttachedToWindow()) {
                    dispose();
                    return;
                }
                runScan(r);
            }
        };

        private final Runnable mTimeoutRunnable = this::dispose;

        DebouncedViewWatcher(View root, String errTag, long timeoutMs, int maxScans, ScanTask task) {
            mRootRef = new WeakReference<>(root);
            mErrTag = errTag;
            mTimeoutMs = timeoutMs;
            mMaxScans = maxScans;
            mTask = task;
            mWasAttached = root.isAttachedToWindow();
        }

        void start() {
            View r = mRootRef.get();
            if (r == null) {
                return;
            }
            if (runScan(r)) {
                return;
            }
            r.addOnAttachStateChangeListener(this);
            ViewTreeObserver vto = r.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.addOnGlobalLayoutListener(this);
            }
            MAIN_HANDLER.postDelayed(mTimeoutRunnable, mTimeoutMs);
            if (mWasAttached) {
                scheduleTrailingScan(120L);
            }
        }

        /** 执行一次扫描；返回 true 表示已完成并已 dispose */
        private boolean runScan(View r) {
            if (mDisposed) {
                return true;
            }
            mTotalScans++;
            int status = SCAN_MISS;
            try {
                status = mTask.scan(r);
            } catch (Throwable t) {
                log(Log.ERROR, TAG, mErrTag, t);
            }
            if (status == SCAN_DONE) {
                dispose();
                return true;
            }
            if (status == SCAN_HIT_CONTINUE) {
                mHadHit = true;
                mMissStreak = 0;
                // 命中后收紧为短收敛窗口（2.5s），兼顾捕获同页晚到卡片与快速自毁
                MAIN_HANDLER.removeCallbacks(mTimeoutRunnable);
                MAIN_HANDLER.postDelayed(mTimeoutRunnable, SETTLE_AFTER_HIT_MS);
            } else {
                mMissStreak++;
                if ((mHadHit && mMissStreak >= 3) || mTotalScans >= mMaxScans) {
                    dispose();
                    return true;
                }
            }
            return false;
        }

        /** 真正的尾随防抖：每次事件重置定时器，并随连续未命中拉大退避间隔 */
        private void scheduleTrailingScan(long baseDelayMs) {
            if (mDisposed) {
                return;
            }
            long delay = baseDelayMs + Math.min(mMissStreak, 4) * 120L;
            MAIN_HANDLER.removeCallbacks(mScanRunnable);
            MAIN_HANDLER.postDelayed(mScanRunnable, delay);
        }

        @Override
        public void onGlobalLayout() {
            scheduleTrailingScan(DEBOUNCE_MS);
        }

        @Override
        public void onViewAttachedToWindow(View v) {
            mWasAttached = true;
            if (!runScan(v)) {
                scheduleTrailingScan(DEBOUNCE_MS);
            }
        }

        @Override
        public void onViewDetachedFromWindow(View v) {
            dispose();
        }

        void dispose() {
            if (mDisposed) {
                return;
            }
            mDisposed = true;
            MAIN_HANDLER.removeCallbacks(mScanRunnable);
            MAIN_HANDLER.removeCallbacks(mTimeoutRunnable);
            View r = mRootRef.get();
            if (r != null) {
                r.removeOnAttachStateChangeListener(this);
                ViewTreeObserver vto = r.getViewTreeObserver();
                if (vto != null && vto.isAlive()) {
                    vto.removeOnGlobalLayoutListener(this);
                }
                if (r.getTag(TAG_WATCHER) == this) {
                    r.setTag(TAG_WATCHER, null);
                }
            }
        }
    }

    /** 目标进程 Context（带缓存，避免反复反射 ActivityThread） */
    private Context targetContext() {
        Context ctx = mAppContext;
        if (ctx != null) {
            return ctx;
        }
        try {
            Object app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                ctx = (Context) app;
                mAppContext = ctx;
                return ctx;
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "target context failed", t);
        }
        return null;
    }

    /** 表盘缓存根目录（优先按 Context 推导，多用户下仍正确；失败回退硬编码路径）。 */
    private File watchFaceRoot() {
        Context ctx = targetContext();
        if (ctx == null) {
            log(Log.ERROR, TAG, "watchFaceRoot: target context is null");
            return null;
        }
        File base = ctx.getExternalFilesDir(null);
        if (base == null) {
            return new File("/storage/emulated/0/Android/data/" + ctx.getPackageName() + "/files/WatchFace");
        }
        return new File(base, "WatchFace");
    }

    // ===================== 两阶段 Hook 安装（P1） =====================

    /**
     * Phase 1（冷启动同步）：仅安装首屏与早期启动必需的 Hook，将非首屏类加载移出冷启动关键路径。
     */
    private void installPhase1Hooks(ClassLoader cl, Map<String, Class<?>> cache) throws Throwable {
        // banner 数据 getter（首页/设备/我的/运动/公告共用底座，受总开关控制）
        hookBannerListGetter(cl, cache, "com.fitness.banner.export.compare.BannerResponseResultV1", "getBannerList");
        hookBannerListGetter(cl, cache, "com.fitness.banner.export.compare.BannerResponseResultV2", "getBannerList");

        if (isEnabled(FLAG_SPLASH)) {
            hookSplashAdPreference(cl, cache);
        }
        // 3.62.0 健康页底部「电商固定投放」/ RN 运营横幅：数据层主方案（首屏即发起请求，必须在 Phase 1）
        if (isEnabled(FLAG_HEALTH_BANNER)) {
            hookNetworkingBanner(cl, cache);
        }
        // YRNCFragment 精准路由（健康页兜底 + 体重/压力/睡眠 RN 页；首页 HealthTabRNFragment 需在 Phase 1 就绪）
        if (isEnabled(FLAG_HEALTH_BANNER)
                || isEnabled(FLAG_WEIGHT_PLAN)
                || isEnabled(FLAG_HEALTH_CONSULT)
                || isEnabled(FLAG_SLEEP_CARDS)) {
            hookYrnFragmentRoutes(cl, cache);
        }
        // 伪装忽略电池优化（早期启动及底部 tab 红点）
        if (isEnabled(FLAG_DEVICE_RED_DOT)) {
            hookPowerManagerBatteryOpt(cl, cache);
        }
        if (isEnabled(FLAG_ANTI_DETECT)) {
            hookSensorHelper(cl, cache);
        }
        // 手环/手机勿扰同步（独立开关，默认关；isSupportZenMode 会在 FitnessApp.onCreate 内触发）
        if (dndSync()) {
            hookDndSync(cl, cache);
        }
        // FitnessApp.onCreate：缓存 Context、刷新位掩码、触发 Phase 2 IdleHandler、执行 DND 权限日志与补挂
        hookFitnessAppOnCreate(cl, cache);
        // MainActivity.onCreate：Phase 2 兜底入口 + 刷新位掩码
        hookMainActivityOnCreate(cl, cache);
    }

    /** 首帧渲染后再异步安装 Phase 2，避免占满冷启动 TTID 关键路径（600ms 保底防主线程持续繁忙） */
    private void schedulePhase2PostFirstFrame() {
        if (mPhase2Installed.get() || !mPhase2PostScheduled.compareAndSet(false, true)) {
            return;
        }
        MAIN_HANDLER.post(() -> {
            if (mPhase2Installed.get()) {
                return;
            }
            Looper.myQueue().addIdleHandler(() -> {
                installPhase2HooksOnce("idle");
                return false;
            });
        });
        MAIN_HANDLER.postDelayed(() -> installPhase2HooksOnce("delay"), 600L);
    }

    private void installPhase2HooksOnce(String trigger) {
        if (!mPhase2Installed.compareAndSet(false, true)) {
            return;
        }
        ClassLoader cl = mTargetClassLoader;
        if (cl == null) {
            return;
        }
        long startNs = SystemClock.elapsedRealtimeNanos();
        Map<String, Class<?>> cache = mInstallClassCache;
        if (cache == null) {
            cache = new HashMap<>(32);
        }
        try {
            if (isEnabled(FLAG_MINE_VIP)) {
                hookMemberVip(cl, cache);
            }
            if (isEnabled(FLAG_MINE_DOCTOR)) {
                hookMineDoctor(cl, cache);
            }
            // RN「我的」页视图树扫描兜底（同时也是表盘导出的备份触发入口）
            if (isEnabled(FLAG_MINE_VIP) || isEnabled(FLAG_MINE_DOCTOR) || faceExport()) {
                hookMineFragmentV4ViewScan(cl, cache);
            }
            if (isEnabled(FLAG_SPORT_BANNER)) {
                hookSportBanner(cl, cache);
            }
            if (isEnabled(FLAG_SPORT_CARDS)) {
                hookSportTabViewScan(cl, cache);
            }
            if (isEnabled(FLAG_HEALTH_CONSULT)) {
                hookPingAnConsult(cl, cache);
            }
            if (isEnabled(FLAG_HEALTH_CONSULT) || isEnabled(FLAG_SLEEP_CARDS)) {
                hookAqViewHide(cl, cache);
            }
            if (isEnabled(FLAG_SLEEP_CARDS)) {
                hookSleepCards(cl, cache);
            }
            if (isEnabled(FLAG_DEVICE_RED_DOT)) {
                hookFaceHelperRedDots(cl, cache);
            }
            if (faceExport()) {
                hookFaceExport(cl, cache);
            }
            if (isEnabled(FLAG_APP_UPDATE)) {
                hookAppUpdateDialog(cl, cache);
            }
            if (isEnabled(FLAG_VIP_POPUP)) {
                hookVipPopup(cl, cache);
            }
            if (debugLog()) {
                long elapsedUs = (SystemClock.elapsedRealtimeNanos() - startNs) / 1000L;
                log(Log.INFO, TAG, "phase2 hooks installed (" + trigger + ") in " + elapsedUs + "us");
            } else {
                log(Log.INFO, TAG, "phase2 hooks installed (" + trigger + ")");
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "phase2 hook install failed", t);
        } finally {
            cache.clear();
            mInstallClassCache = null;
        }
    }

    private void hookFitnessAppOnCreate(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("FitnessApp.onCreate (lifecycle)", () -> {
            Class<?> app = loadClass(cl, cache, "com.xiaomi.fitness.FitnessApp");
            Method onCreate = app.getDeclaredMethod("onCreate");
            onCreate.setAccessible(true);
            hook(onCreate).intercept(chain -> {
                Object self = chain.getThisObject();
                if (self instanceof Context) {
                    mAppContext = (Context) self;
                }
                reloadFlags();
                Object result = chain.proceed();
                if (dndSync()) {
                    logDndPermission();
                    Class<?> zenUtils = mZenUtilsClass;
                    Class<?> syncHelper = mZenSyncHelperClass;
                    if (zenUtils != null && syncHelper != null) {
                        scheduleDndObserverReregister(zenUtils, syncHelper);
                    }
                }
                return result;
            });
        });
    }

    private void hookMainActivityOnCreate(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("MainActivity.onCreate (phase2 post-frame)", () -> {
            Class<?> act = loadClass(cl, cache, "com.xiaomi.fitness.main.MainActivity");
            Method onCreate = act.getDeclaredMethod("onCreate", Bundle.class);
            onCreate.setAccessible(true);
            hook(onCreate).intercept(chain -> {
                reloadFlags();
                Object result = chain.proceed();
                schedulePhase2PostFirstFrame();
                return result;
            });
        });
    }

    // ===================== banner 数据 getter（总开关） =====================

    /**
     * 让 BannerResponseResult.getBannerList() 在总开关开启时返回空列表。
     */
    private void hookBannerListGetter(ClassLoader cl, Map<String, Class<?>> cache,
                                      String clsName, String methodName) {
        tryHook(clsName + "." + methodName, () -> {
            Class<?> clazz = loadClass(cl, cache, clsName);
            Method m = clazz.getDeclaredMethod(methodName);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isFlagOn(FLAG_ALL)) {
                    return chain.proceed();
                }
                if (debugLog()) {
                    log(Log.INFO, TAG, "banner list cleared: " + clsName);
                }
                return Collections.emptyList();
            });
        });
    }

    // ===================== 3.62.0 健康页底部电商投放 / RN 运营横幅（数据层主方案） =====================

    /**
     * 拦截 React Native NetworkingModule.sendRequestInternal(...)：
     * 命中 /ops/v1/resource/banner_list 时跳过真实网络请求，向 JS 发送标准
     * didCompleteNetworkResponse([requestId, "blocked"]) 错误回调并 return null，
     * 触发 he-816 静默返回 [] → he-871 零渲染、零占位、零布局抖动。
     * 全程使用宿主 ClassLoader 反射，不直接引用任何 RN 类。
     */
    private void hookNetworkingBanner(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("NetworkingModule.sendRequestInternal (RN banner)", () -> {
            Class<?> netCls = loadClass(cl, cache, "com.facebook.react.modules.network.NetworkingModule");
            Method target = resolveSendRequestInternal(netCls, cl, cache);
            if (target == null) {
                throw new NoSuchMethodException("NetworkingModule.sendRequestInternal");
            }
            target.setAccessible(true);

            // 预缓存反射句柄（均使用 initialize=false，失败时延迟解析不阻断 hook 安装）
            cacheNetworkingReflectionHandles(netCls, cl, cache);

            hook(target).intercept(chain -> {
                if (!isEnabled(FLAG_HEALTH_BANNER)) {
                    return chain.proceed();
                }
                Object urlObj = chain.getArg(1);
                if (urlObj instanceof String && ((String) urlObj).contains("/ops/v1/resource/banner_list")) {
                    try {
                        Object reqIdObj = chain.getArg(2);
                        int requestId = reqIdObj instanceof Integer ? (Integer) reqIdObj : 0;
                        emitNetworkBlockedError(chain.getThisObject(), requestId);
                        if (debugLog()) {
                            log(Log.INFO, TAG, "RN banner_list blocked: reqId=" + requestId);
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "RN banner_list emit error failed", t);
                    }
                    return null;
                }
                return chain.proceed();
            });
            mRnBannerHookInstalled = true;
        });
    }

    private Method resolveSendRequestInternal(Class<?> netCls, ClassLoader cl, Map<String, Class<?>> cache) {
        try {
            Class<?> readableArray = loadClass(cl, cache, "com.facebook.react.bridge.ReadableArray");
            Class<?> readableMap = loadClass(cl, cache, "com.facebook.react.bridge.ReadableMap");
            return netCls.getDeclaredMethod("sendRequestInternal",
                    String.class, String.class, int.class,
                    readableArray, readableMap, String.class,
                    boolean.class, int.class, boolean.class);
        } catch (Throwable ignored) {
            // 签名微调兜底：按方法名 + 前 3 参数 (String, String, int) 匹配
        }
        for (Method cand : netCls.getDeclaredMethods()) {
            if (!"sendRequestInternal".equals(cand.getName())) {
                continue;
            }
            Class<?>[] ps = cand.getParameterTypes();
            if (ps.length >= 3
                    && ps[0] == String.class
                    && ps[1] == String.class
                    && ps[2] == int.class) {
                return cand;
            }
        }
        return null;
    }

    private void cacheNetworkingReflectionHandles(Class<?> netCls, ClassLoader cl, Map<String, Class<?>> cache) {
        try {
            Method getEmitter = null;
            try {
                getEmitter = netCls.getDeclaredMethod("getEventEmitter");
            } catch (NoSuchMethodException e) {
                try {
                    getEmitter = netCls.getDeclaredMethod("getEventEmitter", String.class);
                } catch (NoSuchMethodException e2) {
                    getEmitter = netCls.getMethod("getEventEmitter");
                }
            }
            getEmitter.setAccessible(true);
            mNetworkingGetEventEmitter = getEmitter;
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cache getEventEmitter deferred: " + t.getMessage());
        }

        try {
            Class<?> argsCls = loadClass(cl, cache, "com.facebook.react.bridge.Arguments");
            Method createArr = argsCls.getMethod("createArray");
            createArr.setAccessible(true);
            mArgumentsCreateArray = createArr;

            Class<?> waCls = loadClass(cl, cache, "com.facebook.react.bridge.WritableArray");
            Method pushInt = waCls.getMethod("pushInt", int.class);
            pushInt.setAccessible(true);
            mWritableArrayPushInt = pushInt;

            Method pushStr = waCls.getMethod("pushString", String.class);
            pushStr.setAccessible(true);
            mWritableArrayPushString = pushStr;
        } catch (Throwable t) {
            log(Log.WARN, TAG, "cache Arguments/WritableArray deferred: " + t.getMessage());
        }

        try {
            Class<?> emitterCls = loadClass(cl, cache,
                    "com.facebook.react.modules.core.DeviceEventManagerModule$RCTDeviceEventEmitter");
            Method emit = emitterCls.getMethod("emit", String.class, Object.class);
            emit.setAccessible(true);
            mEventEmitterEmit = emit;
        } catch (Throwable ignored) {
            // 首次触发时从 emitter 实例类解析
        }
    }

    private void emitNetworkBlockedError(Object networkingModule, int requestId) throws Throwable {
        if (networkingModule == null) {
            return;
        }
        Method getEmitter = mNetworkingGetEventEmitter;
        if (getEmitter == null) {
            try {
                getEmitter = networkingModule.getClass().getDeclaredMethod("getEventEmitter");
            } catch (NoSuchMethodException e) {
                getEmitter = networkingModule.getClass().getDeclaredMethod("getEventEmitter", String.class);
            }
            getEmitter.setAccessible(true);
            mNetworkingGetEventEmitter = getEmitter;
        }
        Object emitter = getEmitter.getParameterTypes().length == 0
                ? getEmitter.invoke(networkingModule)
                : getEmitter.invoke(networkingModule, "sendRequestInternal");
        if (emitter == null) {
            return;
        }

        Method createArr = mArgumentsCreateArray;
        Method pushInt = mWritableArrayPushInt;
        Method pushStr = mWritableArrayPushString;
        if (createArr == null || pushInt == null || pushStr == null) {
            ClassLoader cl = networkingModule.getClass().getClassLoader();
            Class<?> argsCls = Class.forName("com.facebook.react.bridge.Arguments", false, cl);
            createArr = argsCls.getMethod("createArray");
            createArr.setAccessible(true);
            mArgumentsCreateArray = createArr;

            Class<?> waCls = Class.forName("com.facebook.react.bridge.WritableArray", false, cl);
            pushInt = waCls.getMethod("pushInt", int.class);
            pushInt.setAccessible(true);
            mWritableArrayPushInt = pushInt;

            pushStr = waCls.getMethod("pushString", String.class);
            pushStr.setAccessible(true);
            mWritableArrayPushString = pushStr;
        }

        Object args = createArr.invoke(null);
        pushInt.invoke(args, requestId);
        pushStr.invoke(args, "blocked");

        Method emit = mEventEmitterEmit;
        if (emit == null || !emit.getDeclaringClass().isInstance(emitter)) {
            emit = emitter.getClass().getMethod("emit", String.class, Object.class);
            emit.setAccessible(true);
            mEventEmitterEmit = emit;
        }
        emit.invoke(emitter, "didCompleteNetworkResponse", args);
    }

    // ===================== 开屏广告缓存（本地） =====================

    private void hookSplashAdPreference(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("SplashAdPreference.getShowSplashAdItem", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.xiaomi.fitness.login.ad.SplashAdPreference");
            Method m = clazz.getDeclaredMethod("getShowSplashAdItem");
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(FLAG_SPLASH)) {
                    return chain.proceed();
                }
                if (debugLog()) {
                    log(Log.INFO, TAG, "splash ad emptied");
                }
                return null;
            });
        });
    }

    // ===================== 我的 tab：VIP 会员卡 =====================

    private void hookMemberVip(ClassLoader cl, Map<String, Class<?>> cache) throws Throwable {
        String helper = "com.xiaomi.fitness.membership.impl.MembershipHelperImpl";
        Class<?> cont = loadClass(cl, cache, "kotlin.coroutines.Continuation");

        hookSuspendReturnNull(cl, cache, helper, "getPaymentsPromotion", FLAG_MINE_VIP, cont);
        hookSuspendReturnNull(cl, cache, helper, "getOperationConfig", FLAG_MINE_VIP, cont);
        hookSuspendReturnNull(cl, cache, helper, "getVipInfo", FLAG_MINE_VIP, boolean.class, cont);

        hookAidongVipEntrance(cl, cache);
        hookMineVipGone(cl, cache);
    }

    private void hookAidongVipEntrance(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("IWebSyncKt.getSHOW_AIDONG_PAYMENT_ENTRANCE", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.xiaomi.fitness.mine.export.IWebSyncKt");
            Method m = clazz.getDeclaredMethod("getSHOW_AIDONG_PAYMENT_ENTRANCE");
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(FLAG_MINE_VIP)) {
                    return chain.proceed();
                }
                if (debugLog()) {
                    log(Log.INFO, TAG, "aidong vip entrance disabled");
                }
                return false;
            });
        });

        // 防 JS 把开关写回 true
        tryHook("IWebSyncKt.setSHOW_AIDONG_PAYMENT_ENTRANCE", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.xiaomi.fitness.mine.export.IWebSyncKt");
            Method m = clazz.getDeclaredMethod("setSHOW_AIDONG_PAYMENT_ENTRANCE", boolean.class);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(FLAG_MINE_VIP)) {
                    return chain.proceed();
                }
                return null;
            });
        });

        // 3.62.0 修复：废弃 JADX 伪名 m519getVipInfo / m518getVipConfig，
        // 遍历 getDeclaredMethods() 匹配零参 getVipInfo / getVipConfig：
        // void 返回值 → 拦截拉取返回 null；非 void → 返回静态空 LiveData 单例。
        tryHook("MineV4ViewModel vip methods", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.xiaomi.fitness.mine.v4.MineV4ViewModel");
            int matched = 0;
            for (Method cand : clazz.getDeclaredMethods()) {
                String name = cand.getName();
                if ((!"getVipInfo".equals(name) && !"getVipConfig".equals(name))
                        || cand.getParameterTypes().length != 0) {
                    continue;
                }
                final Method target = cand;
                final boolean isVoid = cand.getReturnType() == void.class;
                final String desc = "MineV4ViewModel." + name + (isVoid ? "()V" : "()->LiveData");
                tryHook(desc, () -> {
                    target.setAccessible(true);
                    hook(target).intercept(chain -> {
                        if (!isEnabled(FLAG_MINE_VIP)) {
                            return chain.proceed();
                        }
                        if (debugLog()) {
                            log(Log.INFO, TAG, (isVoid ? "vip fill blocked: " : "vip getter emptied: ") + name);
                        }
                        return isVoid ? null : emptyLiveData();
                    });
                });
                matched++;
            }
            if (matched == 0) {
                log(Log.WARN, TAG, "MineV4ViewModel: no zero-arg getVipInfo/getVipConfig found");
            }
        });
    }

    private void hookSuspendReturnNull(ClassLoader cl, Map<String, Class<?>> cache,
                                       String clsName, String methodName,
                                       int flag, Class<?>... paramTypes) {
        tryHook(clsName + "." + methodName, () -> {
            Class<?> clazz = loadClass(cl, cache, clsName);
            Method m = null;
            try {
                m = clazz.getDeclaredMethod(methodName, paramTypes);
            } catch (NoSuchMethodException e) {
                for (Method cand : clazz.getDeclaredMethods()) {
                    if (methodName.equals(cand.getName())
                            && cand.getParameterTypes().length == paramTypes.length) {
                        m = cand;
                        break;
                    }
                }
                if (m == null) {
                    throw e;
                }
            }
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(flag)) {
                    return chain.proceed();
                }
                if (debugLog()) {
                    log(Log.INFO, TAG, "emptied: " + clsName + "." + methodName);
                }
                return null;
            });
        });
    }

    private void hookMineVipGone(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("MineVipView.onAttachedToWindow", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.xiaomi.fitness.mine.vip.MineVipView");
            Method m = clazz.getDeclaredMethod("onAttachedToWindow");
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                chain.proceed();
                if (!isEnabled(FLAG_MINE_VIP)) {
                    return null;
                }
                try {
                    ((View) chain.getThisObject()).setVisibility(View.GONE);
                    if (debugLog()) {
                        log(Log.INFO, TAG, "MineVipView hidden");
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "MineVipView gone failed", t);
                }
                return null;
            });
        });
    }

    // ===================== 我的 tab：健康问诊卡 =====================

    private void hookMineDoctor(ClassLoader cl, Map<String, Class<?>> cache) throws Throwable {
        Class<?> cont = loadClass(cl, cache, "kotlin.coroutines.Continuation");
        hookSuspendReturnNull(cl, cache, "com.xiaomi.fitness.mine.doctor.DoctorDataRequest",
                "getDoctorDataResult", FLAG_MINE_DOCTOR, cont);

        tryHook("MineV4ViewModel.getDoctorDataResult", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.xiaomi.fitness.mine.v4.MineV4ViewModel");
            Method m = clazz.getDeclaredMethod("getDoctorDataResult");
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(FLAG_MINE_DOCTOR)) {
                    return chain.proceed();
                }
                return null;
            });

            Method m2 = clazz.getDeclaredMethod("getDoctorDataResultLiveData");
            m2.setAccessible(true);
            hook(m2).intercept(chain -> {
                if (!isEnabled(FLAG_MINE_DOCTOR)) {
                    return chain.proceed();
                }
                if (debugLog()) {
                    log(Log.INFO, TAG, "doctor liveData getter emptied");
                }
                return emptyLiveData();
            });
        });
    }

    // ===================== RN「我的」页与运动页视图扫描 =====================

    private void hookMineFragmentV4ViewScan(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("MineFragmentV4.onViewCreated (view scan)", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.xiaomi.fitness.mine.v4.MineFragmentV4");
            Method m = clazz.getDeclaredMethod("onViewCreated", View.class, Bundle.class);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                Object result = chain.proceed();
                final View root = (View) chain.getArg(0);
                if (root != null && (isEnabled(FLAG_MINE_VIP) || isEnabled(FLAG_MINE_DOCTOR))) {
                    watchView(root, "mine view scan error", RN_WATCH_TIMEOUT_MS, this::scanAndHideMineRoot);
                }
                // 表盘导出备份触发：开"我的"页即在后台线程扫一次缓存
                scheduleExportScan();
                return result;
            });
        });
    }

    private void hookSportTabViewScan(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("SportTabV4Fragment.onViewCreated (view scan)", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.xiaomi.fitness.sport.sporttab.SportTabV4Fragment");
            Method m = clazz.getDeclaredMethod("onViewCreated", View.class, Bundle.class);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                Object result = chain.proceed();
                final View root = (View) chain.getArg(0);
                if (root != null && isEnabled(FLAG_SPORT_CARDS)) {
                    watchView(root, "sport view scan error", RN_WATCH_TIMEOUT_MS,
                            r -> scanAndHideSportInternal(r, r) ? SCAN_HIT_CONTINUE : SCAN_MISS);
                }
                return result;
            });
        });
    }

    /** aqContainer 资源 id（首次扫描时按包名解析） */
    private int mAqContainerResId;

    /**
     * 运动页锚点策略：找到「训练指标」文本，其所在行之后的所有兄弟（运动团/活动推荐
     * 运营区）整体 GONE；命中并禁用滚动后返回 true 停止重复扫描。
     */
    private boolean scanAndHideSportInternal(View root, View v) {
        if (v == null || v.getVisibility() == View.GONE || !isEnabled(FLAG_SPORT_CARDS)) {
            return false;
        }
        if (v instanceof TextView) {
            if (csContains(((TextView) v).getText(), "训练指标")) {
                return hideBelowAnchor(root, v);
            }
            return false;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (scanAndHideSportInternal(root, vg.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 找到锚点行容器，GONE 其所在内容列中位于其后的所有兄弟，并禁用滚动（命中后打标停扫） */
    private boolean hideBelowAnchor(View root, View anchorText) {
        try {
            View row = anchorText;
            ViewParent pp = anchorText.getParent();
            if (pp instanceof ViewGroup) {
                ViewGroup pvg = (ViewGroup) pp;
                if (pvg.getHeight() <= 220) {
                    row = pvg;
                }
            }
            ViewGroup contentCol = null;
            ViewParent p = row.getParent();
            while (p instanceof ViewGroup) {
                ViewGroup pv = (ViewGroup) p;
                if (pv.getHeight() >= 1200) {
                    contentCol = pv;
                    break;
                }
                p = pv.getParent();
            }
            if (contentCol == null) {
                if (!isHandled(row)) {
                    markHandled(row);
                    row.setVisibility(View.GONE);
                    shiftSiblingsAfter(row);
                }
                return false;
            }
            View target = row;
            ViewParent tp = row.getParent();
            while (tp != contentCol && tp instanceof ViewGroup) {
                target = (View) tp;
                tp = tp.getParent();
            }
            boolean after = false;
            int gone = 0;
            for (int i = 0; i < contentCol.getChildCount(); i++) {
                View child = contentCol.getChildAt(i);
                if (child == target) {
                    after = true;
                    continue;
                }
                if (after && child.getVisibility() != View.GONE) {
                    child.setVisibility(View.GONE);
                    markHandled(child);
                    gone++;
                }
            }
            if (gone > 0) {
                log(Log.INFO, TAG, "sport anchor: hidden below 训练指标, removed=" + gone);
            }
            disableSportScroll(root);
            return gone > 0;
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hideBelowAnchor error", t);
            return false;
        }
    }

    /** 遍历视图树找 ReactScrollView 并禁用滚动；命中后在 root 打标停止重复扫描 */
    private boolean disableSportScroll(View root) {
        if (root == null) {
            return false;
        }
        if (Boolean.TRUE.equals(root.getTag(TAG_SCROLL_DISABLED))) {
            return true;
        }
        boolean found = disableSportScrollDfs(root);
        if (found) {
            root.setTag(TAG_SCROLL_DISABLED, Boolean.TRUE);
        }
        return found;
    }

    private boolean disableSportScrollDfs(View v) {
        try {
            if (v == null || v.getVisibility() == View.GONE) {
                return false;
            }
            String clsName = v.getClass().getName();
            if (clsName.contains("ReactScrollView") || clsName.contains("ReactHorizontalScrollView")) {
                try {
                    Method m = mSetScrollEnabled;
                    if (m == null || !m.getDeclaringClass().isInstance(v)) {
                        m = v.getClass().getMethod("setScrollEnabled", boolean.class);
                        m.setAccessible(true);
                        mSetScrollEnabled = m;
                    }
                    m.invoke(v, false);
                    log(Log.INFO, TAG, "scroll disabled: " + v.getClass().getSimpleName());
                    return true;
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "setScrollEnabled fail", t);
                    return false;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    if (disableSportScrollDfs(vg.getChildAt(i))) {
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "disableSportScroll error", t);
        }
        return false;
    }

    private int scanAndHideMineRoot(View root) {
        boolean vipOn = isEnabled(FLAG_MINE_VIP);
        boolean doctorOn = isEnabled(FLAG_MINE_DOCTOR);
        if (!vipOn && !doctorOn) {
            return SCAN_DONE;
        }
        return scanAndHideInternal(root, vipOn, doctorOn) ? SCAN_HIT_CONTINUE : SCAN_MISS;
    }

    private boolean scanAndHideInternal(View v, boolean vipOn, boolean doctorOn) {
        if (v == null || v.getVisibility() == View.GONE) {
            return false;
        }
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null && cs.length() > 0 && isAdText(cs, vipOn, doctorOn)) {
                hideCardContaining(v, cs, vipOn, doctorOn);
                return true;
            }
            return false;
        }
        boolean hit = false;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (scanAndHideInternal(vg.getChildAt(i), vipOn, doctorOn)) {
                    hit = true;
                }
            }
        }
        return hit;
    }

    private void hideCardContaining(View textView, CharSequence text, boolean vipOn, boolean doctorOn) {
        try {
            View row = textView;
            ViewParent pp = textView.getParent();
            if (pp instanceof ViewGroup) {
                ViewGroup pvg = (ViewGroup) pp;
                if (pvg.getHeight() <= 220) {
                    row = pvg;
                }
            }
            collapseUp(row, text, vipOn, doctorOn);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hideCardContaining error", t);
        }
    }

    /** 逐层上卷：GONE 当前节点 → 上移兄弟 → 若父容器无正常文案则继续上卷 */
    private void collapseUp(View node, CharSequence text, boolean vipOn, boolean doctorOn) {
        if (isHandled(node)) {
            return;
        }
        if (node.getVisibility() == View.GONE) {
            markHandled(node);
            return;
        }
        markHandled(node);
        node.setVisibility(View.GONE);
        log(Log.INFO, TAG, "hidden: " + previewText(text)
                + " layer=" + node.getClass().getSimpleName() + " (h=" + node.getHeight() + ")");
        shiftSiblingsAfter(node);

        ViewParent p = node.getParent();
        if (p instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) p;
            if (!containsNormalText(parent, vipOn, doctorOn)) {
                collapseUp(parent, text, vipOn, doctorOn);
            }
        }
    }

    /** 该视图（含后代）是否包含「正常文案」（非广告的文本） */
    private boolean containsNormalText(View v, boolean vipOn, boolean doctorOn) {
        if (v == null || v.getVisibility() == View.GONE) {
            return false;
        }
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t == null || t.length() == 0) {
                return false;
            }
            return !isAdText(t, vipOn, doctorOn);
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsNormalText(vg.getChildAt(i), vipOn, doctorOn)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 把同父容器中位于 goneView 之后的兄弟上移（按序号，不依赖 RN 布局坐标） */
    private void shiftSiblingsAfter(View goneView) {
        try {
            ViewParent p = goneView.getParent();
            if (!(p instanceof ViewGroup)) {
                return;
            }
            ViewGroup vg = (ViewGroup) p;
            int h = goneView.getHeight();
            if (h <= 0) {
                return;
            }
            boolean after = false;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child == goneView) {
                    after = true;
                    continue;
                }
                if (after && child.getVisibility() != View.GONE) {
                    child.setTranslationY(child.getTranslationY() - h);
                    if (debugLog()) {
                        log(Log.INFO, TAG, "shifted up by " + h + ": " + child.getClass().getSimpleName());
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "shiftSiblingsAfter error", t);
        }
    }

    /** 广告文案关键词（VIP 卡 + 问诊卡），零分配匹配 */
    private boolean isAdText(CharSequence text, boolean vipOn, boolean doctorOn) {
        if (vipOn) {
            if (csContains(text, "立即开通") || csContains(text, "小米运动健康会员")
                    || csContains(text, "全量表盘") || csContains(text, "专业健康管家")
                    || csContains(text, "总有一款让您满心欢喜")) {
                return true;
            }
        }
        if (doctorOn) {
            if (csContains(text, "健康问诊") || csContains(text, "公立医生在线问诊")
                    || csContains(text, "开通会员立享公立医生")) {
                return true;
            }
        }
        return false;
    }

    // ===================== 运动页轮播 Banner =====================

    private void hookSportBanner(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("BannerImpl sport banner", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.fitness.banner.export.BannerImpl");
            Class<?> fn = loadClass(cl, cache, "kotlin.jvm.functions.Function1");
            try {
                Method inv = fn.getMethod("invoke", Object.class);
                inv.setAccessible(true);
                mFunction1Invoke = inv;
            } catch (Throwable t) {
                log(Log.WARN, TAG, "cache Function1.invoke deferred: " + t.getMessage());
            }

            hookAsyncV1(clazz, fn, cl, cache);
            hookAsyncV2(clazz, fn, cl, cache);
        });
    }

    private void hookAsyncV1(Class<?> clazz, Class<?> fn, ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("BannerImpl.getBannerListAsyncV1", () -> {
            Method m = null;
            try {
                Class<?> reqV1 = loadClass(cl, cache, "com.fitness.banner.export.BannerRequestParam");
                m = clazz.getDeclaredMethod("getBannerListAsyncV1", reqV1, fn, fn);
            } catch (NoSuchMethodException e) {
                for (Method cand : clazz.getDeclaredMethods()) {
                    if ("getBannerListAsyncV1".equals(cand.getName())
                            && cand.getParameterTypes().length == 3) {
                        m = cand;
                        break;
                    }
                }
                if (m == null) {
                    throw e;
                }
            }
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(FLAG_SPORT_BANNER)) {
                    return chain.proceed();
                }
                invokeFunction1(chain.getArg(1), Collections.emptyList());
                return null;
            });
        });
    }

    private void hookAsyncV2(Class<?> clazz, Class<?> fn, ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("BannerImpl.getBannerListAsyncV2", () -> {
            Method m = null;
            try {
                Class<?> reqV2 = loadClass(cl, cache, "com.fitness.banner.export.BannerRequestParamV2");
                Class<?> scope = loadClass(cl, cache, "kotlinx.coroutines.CoroutineScope");
                m = clazz.getDeclaredMethod("getBannerListAsyncV2", reqV2, fn, fn, scope);
            } catch (NoSuchMethodException e) {
                for (Method cand : clazz.getDeclaredMethods()) {
                    if ("getBannerListAsyncV2".equals(cand.getName())
                            && cand.getParameterTypes().length == 4) {
                        m = cand;
                        break;
                    }
                }
                if (m == null) {
                    throw e;
                }
            }
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(FLAG_SPORT_BANNER)) {
                    return chain.proceed();
                }
                invokeFunction1(chain.getArg(1), Collections.emptyList());
                return null;
            });
        });
    }

    /** 跨 ClassLoader 反射调用宿主 Function1.invoke(Object)，替代 instanceof 强转 */
    private void invokeFunction1(Object fnObj, Object arg) {
        if (fnObj == null) {
            return;
        }
        try {
            Method inv = mFunction1Invoke;
            if (inv == null || !inv.getDeclaringClass().isInstance(fnObj)) {
                inv = fnObj.getClass().getMethod("invoke", Object.class);
                inv.setAccessible(true);
                mFunction1Invoke = inv;
            }
            inv.invoke(fnObj, arg);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Function1.invoke failed", t);
        }
    }

    // ===================== 健康页问诊卡片 =====================

    private void hookPingAnConsult(ClassLoader cl, Map<String, Class<?>> cache) {
        String clsName = "com.xiaomi.fitness.util.PingAnHealthExtKt";
        tryHook(clsName, () -> {
            Class<?> clazz = loadClass(cl, cache, clsName);
            Class<?> cardView = loadClass(cl, cache, "com.xiaomi.fitness.view.HealthBannerCardSetView");
            for (String name : new String[]{"bindOneBanner", "bindTwoBanners"}) {
                final String methodName = name;
                tryHook(clsName + "." + methodName, () -> {
                    Method m = clazz.getDeclaredMethod(methodName, cardView, int.class, String.class);
                    m.setAccessible(true);
                    hook(m).intercept(chain -> {
                        if (!isEnabled(FLAG_HEALTH_CONSULT)) {
                            return chain.proceed();
                        }
                        if (debugLog()) {
                            log(Log.INFO, TAG, "consult card blocked: PingAnHealthExtKt." + methodName);
                        }
                        return null;
                    });
                });
            }
        });
    }

    /**
     * 睡眠/心率页顶部「蚂蚁阿福 AI 解读」卡及睡眠原生卡：改用 findViewById(resId) O(1) 直达 + 事件驱动守护。
     * SleepDayItemFragment 在 FLAG_HEALTH_CONSULT 或 FLAG_SLEEP_CARDS 任一开启时挂钩；
     * HrmDayItemFragment 仅在 FLAG_HEALTH_CONSULT 开启时挂钩。
     */
    private void hookAqViewHide(ClassLoader cl, Map<String, Class<?>> cache) {
        List<String> hosts = new ArrayList<>(2);
        if (isEnabled(FLAG_HEALTH_CONSULT) || isEnabled(FLAG_SLEEP_CARDS)) {
            hosts.add("com.xiaomi.fitness.health.sleep.ui.SleepDayItemFragment");
        }
        if (isEnabled(FLAG_HEALTH_CONSULT)) {
            hosts.add("com.xiaomi.fitness.health.hrm.HrmDayItemFragment");
        }
        for (String host : hosts) {
            final boolean isSleepHost = host.contains("Sleep");
            tryHook(host + ".onViewCreated (AqView hide)", () -> {
                Class<?> clazz = loadClass(cl, cache, host);
                Method m = clazz.getDeclaredMethod("onViewCreated", View.class, Bundle.class);
                m.setAccessible(true);
                hook(m).intercept(chain -> {
                    Object result = chain.proceed();
                    View root = (View) chain.getArg(0);
                    if (root != null) {
                        watchView(root, "AqView scan error", NATIVE_WATCH_TIMEOUT_MS, v -> {
                            boolean aqDone = !isEnabled(FLAG_HEALTH_CONSULT) || hideAqCard(v);
                            boolean sleepDone = !isSleepHost || !isEnabled(FLAG_SLEEP_CARDS) || hideSleepCards(v);
                            return (aqDone && sleepDone) ? SCAN_DONE : SCAN_MISS;
                        });
                    }
                    return result;
                });
            });
        }
    }

    /** O(1) findViewById 直达 aqContainer 并 GONE */
    private boolean hideAqCard(View root) {
        if (root == null || !isEnabled(FLAG_HEALTH_CONSULT)) {
            return true;
        }
        if (mAqContainerResId == 0 && root.getResources() != null) {
            mAqContainerResId = root.getResources().getIdentifier(
                    "aqContainer", "id", root.getContext().getPackageName());
        }
        if (mAqContainerResId == 0) {
            return false;
        }
        View target = root.findViewById(mAqContainerResId);
        if (target == null) {
            return false;
        }
        return goneOnce(target, "aqContainer");
    }

    // ===================== 睡眠页研究/改善运营卡 =====================

    private int mSleepResearchResId;
    private int mSleepInterfereResId;

    private void hookSleepCards(ClassLoader cl, Map<String, Class<?>> cache) {
        String clsName = "com.xiaomi.fitness.health.sleep.ui.SleepHealthBannerCardSetLayout";
        tryHook(clsName, () -> {
            Class<?> clazz = loadClass(cl, cache, clsName);

            tryHook(clsName + ".setSleepHealthBanner", () -> {
                Method m = clazz.getDeclaredMethod("setSleepHealthBanner", Integer.class);
                m.setAccessible(true);
                hook(m).intercept(chain -> {
                    Object result = chain.proceed();
                    Object self = chain.getThisObject();
                    if (self instanceof View && isEnabled(FLAG_SLEEP_CARDS)) {
                        watchView((View) self, "sleep card scan error",
                                NATIVE_WATCH_TIMEOUT_MS,
                                v -> hideSleepCards(v) ? SCAN_DONE : SCAN_MISS);
                    }
                    return result;
                });
            });

            tryHook(clsName + ".updateSleepInterfereVisibility", () -> {
                Class<?> fn = loadClass(cl, cache, "kotlin.jvm.functions.Function0");
                Method m = clazz.getDeclaredMethod("updateSleepInterfereVisibility", boolean.class, fn);
                m.setAccessible(true);
                hook(m).intercept(chain -> {
                    if (!isEnabled(FLAG_SLEEP_CARDS)) {
                        return chain.proceed();
                    }
                    if (debugLog()) {
                        log(Log.INFO, TAG, "sleepInterfere blocked (updateSleepInterfereVisibility)");
                    }
                    return null;
                });
            });
        });
    }

    /** O(1) findViewById 直达睡眠研究卡与改善计划卡容器并 GONE */
    private boolean hideSleepCards(View root) {
        if (root == null || !isEnabled(FLAG_SLEEP_CARDS)) {
            return true;
        }
        if (root.getResources() != null) {
            String pkg = root.getContext().getPackageName();
            if (mSleepResearchResId == 0) {
                mSleepResearchResId = root.getResources().getIdentifier(
                        "healthSleepResearchLayoutSet", "id", pkg);
            }
            if (mSleepInterfereResId == 0) {
                mSleepInterfereResId = root.getResources().getIdentifier(
                        "sleepInterfereLayout", "id", pkg);
            }
        }
        boolean hitResearch = false;
        boolean hitInterfere = false;
        if (mSleepResearchResId != 0) {
            View v = root.findViewById(mSleepResearchResId);
            if (v != null) {
                hitResearch = goneOnce(v, "sleep research card");
            }
        }
        if (mSleepInterfereResId != 0) {
            View v = root.findViewById(mSleepInterfereResId);
            if (v != null) {
                hitInterfere = goneOnce(v, "sleep interfere card");
            }
        }
        return hitResearch && hitInterfere;
    }

    /** GONE 一次并用 View.setTag 去重；若本次实际将其设为 GONE 或已处理则返回 true */
    private boolean goneOnce(View v, String what) {
        if (isHandled(v)) {
            if (v.getVisibility() != View.GONE) {
                v.setVisibility(View.GONE);
            }
            return true;
        }
        if (v.getVisibility() == View.GONE) {
            return false; // 尚未被宿主显示，继续轻量守护以防异步置 VISIBLE
        }
        markHandled(v);
        v.setVisibility(View.GONE);
        log(Log.INFO, TAG, "hidden: " + what + " (" + v.getClass().getSimpleName() + ")");
        return true;
    }

    // ===================== YRNCFragment 按页面精准路由（P0 + 3.62.0 健康页兜底） =====================

    private static final int YRN_ROUTE_NONE = 0;
    private static final int YRN_ROUTE_HEALTH_TAB = 1;
    private static final int YRN_ROUTE_WEIGHT = 2;
    private static final int YRN_ROUTE_STRESS = 3;
    private static final int YRN_ROUTE_SLEEP = 4;
    private static final int YRN_ROUTE_GENERIC_DETAIL = 5;

    /**
     * YRNCFragment.onResume 精准路由：
     * - HealthTabRNFragment → 仅走健康页底部运营横幅视图兜底（0 体重/压力/睡眠扫描）
     * - MineFragmentV4 / SportTabV4Fragment / Device 等非目标页 → 0 扫描
     * - 体重 / 压力 / 睡眠 RN 页 → 按路由参数只跑对应 1 条规则；若参数不可区分则单趟统一扫描
     * 全部走事件驱动 + 80ms 防抖 + 命中即停 + 15s 超时自毁 + detach 立即注销。
     */
    private void hookYrnFragmentRoutes(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("YRNCFragment.onResume (routed RN scan)", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.xiaomi.yrn.controller.ui.YRNCFragment");
            Method m = clazz.getDeclaredMethod("onResume");
            m.setAccessible(true);

            // 预缓存 Fragment.getView / getArguments
            try {
                Method gv = clazz.getMethod("getView");
                gv.setAccessible(true);
                mFragmentGetView = gv;
            } catch (Throwable ignored) {
                // 延迟解析
            }
            try {
                Method ga = clazz.getMethod("getArguments");
                ga.setAccessible(true);
                mFragmentGetArguments = ga;
            } catch (Throwable ignored) {
                // 延迟解析
            }

            hook(m).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object frag = chain.getThisObject();
                    if (frag == null) {
                        return result;
                    }
                    int route = classifyYrnRoute(frag);
                    if (route == YRN_ROUTE_NONE) {
                        return result;
                    }
                    View root = invokeFragmentGetView(frag);
                    if (root == null) {
                        return result;
                    }
                    switch (route) {
                        case YRN_ROUTE_HEALTH_TAB:
                            if (isEnabled(FLAG_HEALTH_BANNER) && !mRnBannerHookInstalled) {
                                final int[] anchorMisses = new int[1];
                                watchView(root, "health banner fallback error",
                                        RN_WATCH_TIMEOUT_MS,
                                        r -> hideHealthBannerFallback(r, anchorMisses));
                            }
                            break;
                        case YRN_ROUTE_WEIGHT:
                            if (isEnabled(FLAG_WEIGHT_PLAN)) {
                                watchView(root, "weight plan scan error",
                                        RN_WATCH_TIMEOUT_MS,
                                        r -> hideWeightPlanCard(r) ? SCAN_DONE : SCAN_MISS);
                            }
                            break;
                        case YRN_ROUTE_STRESS:
                            if (isEnabled(FLAG_HEALTH_CONSULT)) {
                                watchView(root, "stress consult scan error",
                                        RN_WATCH_TIMEOUT_MS,
                                        r -> hideStressConsultRoot(r) ? SCAN_DONE : SCAN_MISS);
                            }
                            break;
                        case YRN_ROUTE_SLEEP:
                            if (isEnabled(FLAG_SLEEP_CARDS)) {
                                watchView(root, "sleep research scan error",
                                        RN_WATCH_TIMEOUT_MS,
                                        r -> hideSleepResearchCard(r) ? SCAN_HIT_CONTINUE : SCAN_MISS);
                            }
                            break;
                        case YRN_ROUTE_GENERIC_DETAIL:
                            if (isEnabled(FLAG_WEIGHT_PLAN)
                                    || isEnabled(FLAG_HEALTH_CONSULT)
                                    || isEnabled(FLAG_SLEEP_CARDS)) {
                                watchView(root, "RN detail scan error",
                                        RN_WATCH_TIMEOUT_MS, this::scanDetailRnUnified);
                            }
                            break;
                        default:
                            break;
                    }
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "YRNCFragment route error", t);
                }
                return result;
            });
        });
    }

    private View invokeFragmentGetView(Object frag) throws Throwable {
        Method gv = mFragmentGetView;
        if (gv == null) {
            gv = frag.getClass().getMethod("getView");
            gv.setAccessible(true);
            mFragmentGetView = gv;
        }
        Object v = gv.invoke(frag);
        return v instanceof View ? (View) v : null;
    }

    private int classifyYrnRoute(Object frag) {
        String clsName = frag.getClass().getName();
        if ("com.xiaomi.fitness.homepage.HealthTabRNFragment".equals(clsName)) {
            return YRN_ROUTE_HEALTH_TAB;
        }
        // 我的/运动已有专属 onViewCreated hook；设备/主页其他 Tab 非目标页 → 0 扫描
        if (clsName.contains("MineFragment")
                || clsName.contains("SportTab")
                || clsName.contains("DeviceTab")
                || clsName.contains("DeviceFragment")) {
            return YRN_ROUTE_NONE;
        }
        // 尝试从 Fragment arguments 识别具体 RN 页面
        try {
            Method ga = mFragmentGetArguments;
            if (ga == null) {
                ga = frag.getClass().getMethod("getArguments");
                ga.setAccessible(true);
                mFragmentGetArguments = ga;
            }
            Object argsObj = ga.invoke(frag);
            if (argsObj instanceof Bundle) {
                String info = argsObj.toString().toLowerCase(Locale.ROOT);
                if (info.contains("weight") || info.contains("body_composition")) {
                    return YRN_ROUTE_WEIGHT;
                }
                if (info.contains("stress") || info.contains("pressure")) {
                    return YRN_ROUTE_STRESS;
                }
                if (info.contains("sleep")) {
                    return YRN_ROUTE_SLEEP;
                }
                if (info.contains("mine") || info.contains("sport") || info.contains("device")) {
                    return YRN_ROUTE_NONE;
                }
            }
        } catch (Throwable ignored) {
            // 读取参数失败则回退单趟统一扫描
        }
        return YRN_ROUTE_GENERIC_DETAIL;
    }

    /**
     * 3.62.0 健康页底部「电商固定投放 / 好物精选」视图层兜底：
     * 锚定 TextView("管理健康功能") 所在行容器，检查紧邻后一个兄弟容器是否含
     * HorizontalScrollView 轮播结构，命中后整体 View.GONE 并停止监听；
     * 若已定位到「管理健康功能」且连续 3 次其紧邻兄弟均无 HorizontalScrollView，
     * 说明数据层已成功截断，提前返回 SCAN_DONE 停扫（滑动零额外开销）。
     */
    private int hideHealthBannerFallback(View root, int[] anchorMisses) {
        if (root == null || !isEnabled(FLAG_HEALTH_BANNER)) {
            return SCAN_DONE;
        }
        View anchor = findTextViewContaining(root, "管理健康功能");
        if (anchor == null) {
            return SCAN_MISS;
        }
        View node = anchor;
        ViewParent p = node.getParent();
        int levels = 0;
        while (p instanceof ViewGroup && levels < 6) {
            ViewGroup parent = (ViewGroup) p;
            int idx = parent.indexOfChild(node);
            if (idx >= 0 && idx + 1 < parent.getChildCount()) {
                View next = parent.getChildAt(idx + 1);
                if (next != null && containsHorizontalScrollView(next, 0, 8)) {
                    if (next.getVisibility() != View.GONE) {
                        markHandled(next);
                        next.setVisibility(View.GONE);
                        log(Log.INFO, TAG, "health banner fallback hidden: "
                                + next.getClass().getSimpleName() + " (h=" + next.getHeight() + ")");
                    }
                    return SCAN_DONE;
                }
            }
            node = parent;
            p = parent.getParent();
            levels++;
        }
        anchorMisses[0]++;
        return anchorMisses[0] >= 3 ? SCAN_DONE : SCAN_MISS;
    }

    private View findTextViewContaining(View v, String kw) {
        if (v == null || v.getVisibility() == View.GONE) {
            return null;
        }
        if (v instanceof TextView) {
            return csContains(((TextView) v).getText(), kw) ? v : null;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View hit = findTextViewContaining(vg.getChildAt(i), kw);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    private boolean containsHorizontalScrollView(View v, int depth, int maxDepth) {
        if (v == null || depth > maxDepth) {
            return false;
        }
        if (v instanceof HorizontalScrollView) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsHorizontalScrollView(vg.getChildAt(i), depth + 1, maxDepth)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 通用详情 RN 页单趟统一扫描（当 Bundle 参数无法提前区分体重/压力/睡眠时，单次 DFS 覆盖已启用的规则） */
    private int scanDetailRnUnified(View root) {
        if (root == null) {
            return SCAN_DONE;
        }
        boolean weightOn = isEnabled(FLAG_WEIGHT_PLAN);
        boolean consultOn = isEnabled(FLAG_HEALTH_CONSULT);
        boolean sleepOn = isEnabled(FLAG_SLEEP_CARDS);
        if (!weightOn && !consultOn && !sleepOn) {
            return SCAN_DONE;
        }
        boolean[] flags = new boolean[2]; // [0]=anyHit, [1]=isStressPage
        // 若开启压力问诊，单趟同时记录是否看到「了解压力」
        List<View> pendingConsultTitles = consultOn ? new ArrayList<>(2) : null;
        scanDetailDfs(root, weightOn, sleepOn, pendingConsultTitles, flags);
        if (consultOn && flags[1] && pendingConsultTitles != null && !pendingConsultTitles.isEmpty()) {
            for (View tv : pendingConsultTitles) {
                if (hideWholeCardByMarker(tv, "健康问诊", STRESS_CONSULT_MARKER)) {
                    flags[0] = true;
                }
            }
        }
        return flags[0] ? SCAN_HIT_CONTINUE : SCAN_MISS;
    }

    private void scanDetailDfs(View v, boolean weightOn, boolean sleepOn,
                               List<View> pendingConsultTitles, boolean[] flags) {
        if (v == null || v.getVisibility() == View.GONE) {
            return;
        }
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs == null || cs.length() == 0) {
                return;
            }
            if (weightOn && csContains(cs, "个性化减重方案")) {
                if (hideWholeCardByMarker(v, "个性化减重方案", WEIGHT_PLAN_MARKER)) {
                    flags[0] = true;
                }
                return;
            }
            if (sleepOn) {
                if (csEquals(cs, "健康研究") || csContains(cs, "睡眠呼吸暂停研究")
                        || csContains(cs, "睡眠健康研究")) {
                    if (hideWholeCardByMarker(v, previewText(cs), "仅供参考")) {
                        flags[0] = true;
                    }
                    return;
                } else if (csContains(cs, "睡眠改善计划")) {
                    if (hideWholeCardByMarker(v, previewText(cs), "改善您的睡眠")) {
                        flags[0] = true;
                    }
                    return;
                }
            }
            if (pendingConsultTitles != null) {
                if (!flags[1] && csContains(cs, "了解压力")) {
                    flags[1] = true;
                } else if (csContains(cs, "健康问诊")) {
                    pendingConsultTitles.add(v);
                }
            }
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                scanDetailDfs(vg.getChildAt(i), weightOn, sleepOn, pendingConsultTitles, flags);
            }
        }
    }

    private boolean hideStressConsultRoot(View root) {
        if (root == null || !isEnabled(FLAG_HEALTH_CONSULT)) {
            return true;
        }
        if (!subtreeHasText(root, "了解压力", 0, 30)) {
            return false;
        }
        return hideStressConsultCard(root);
    }

    private boolean hideStressConsultCard(View v) {
        if (v == null || v.getVisibility() == View.GONE) {
            return false;
        }
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null && cs.length() > 0 && csContains(cs, "健康问诊")) {
                return hideWholeCardByMarker(v, "健康问诊", STRESS_CONSULT_MARKER);
            }
            return false;
        }
        boolean hit = false;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hideStressConsultCard(vg.getChildAt(i))) {
                    hit = true;
                }
            }
        }
        return hit;
    }

    private boolean hideSleepResearchCard(View v) {
        if (v == null || v.getVisibility() == View.GONE || !isEnabled(FLAG_SLEEP_CARDS)) {
            return false;
        }
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null && cs.length() > 0) {
                if (csEquals(cs, "健康研究") || csContains(cs, "睡眠呼吸暂停研究")
                        || csContains(cs, "睡眠健康研究")) {
                    return hideWholeCardByMarker(v, previewText(cs), "仅供参考");
                } else if (csContains(cs, "睡眠改善计划")) {
                    return hideWholeCardByMarker(v, previewText(cs), "改善您的睡眠");
                }
            }
            return false;
        }
        boolean hit = false;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hideSleepResearchCard(vg.getChildAt(i))) {
                    hit = true;
                }
            }
        }
        return hit;
    }

    private boolean hideWeightPlanCard(View v) {
        if (v == null || v.getVisibility() == View.GONE || !isEnabled(FLAG_WEIGHT_PLAN)) {
            return false;
        }
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null && cs.length() > 0 && csContains(cs, "个性化减重方案")) {
                return hideWholeCardByMarker(v, "个性化减重方案", WEIGHT_PLAN_MARKER);
            }
            return false;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hideWeightPlanCard(vg.getChildAt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 减重方案卡内标记文案（与标题同卡，用于定位卡片容器） */
    private static final String WEIGHT_PLAN_MARKER = "计划减重";
    /** 压力问诊卡内标记文案（与标题同卡，用于定位卡片容器） */
    private static final String STRESS_CONSULT_MARKER = "会员免费";

    /**
     * 整卡移除：
     * 1) 从标题上卷到同时包含标题与标记的最小容器 = 卡片本体；
     * 2) 外层同尺寸包裹（clickable 外壳）一并归入；
     * 3) GONE + 链式上移填空白（reassertShiftChain）。
     * 返回 true 表示整卡已成功定位并隐藏。
     */
    private boolean hideWholeCardByMarker(View titleView, String titleKw, String markerKw) {
        try {
            ViewParent p = titleView.getParent();
            int levels = 0;
            View card = null;
            while (p instanceof ViewGroup && levels < 6) {
                ViewGroup pv = (ViewGroup) p;
                if (subtreeHasText(pv, markerKw, 0, 5)) {
                    card = pv;
                    break;
                }
                p = pv.getParent();
                levels++;
            }
            if (card == null || card.getHeight() <= 100) {
                hideCardContaining(titleView, titleKw, isEnabled(FLAG_MINE_VIP), isEnabled(FLAG_MINE_DOCTOR));
                return false;
            }
            ViewParent pp = card.getParent();
            if (pp instanceof ViewGroup && !(pp instanceof ScrollView)) {
                ViewGroup outer = (ViewGroup) pp;
                if (Math.abs(outer.getHeight() - card.getHeight()) < 120) {
                    card = outer;
                }
            }
            markHandled(card);
            if (card.getVisibility() != View.GONE) {
                card.setVisibility(View.GONE);
                log(Log.INFO, TAG, "hidden: " + titleKw + "整卡 layer="
                        + card.getClass().getSimpleName() + " (h=" + card.getHeight() + ")");
            }
            reassertShiftChain(card);
            return true;
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hideWholeCard error", t);
            return false;
        }
    }

    /**
     * 重申上移（祖先链）：从卡片逐层上卷，ScrollView 或复用容器处停。
     * 只认带 TAG_HANDLED 标记的我方隐藏，App 自藏的不动。
     */
    private void reassertShiftChain(View card) {
        try {
            ViewParent p = card.getParent();
            int levels = 0;
            while (p instanceof ViewGroup && levels < 10) {
                ViewGroup vg = (ViewGroup) p;
                if (vg instanceof ScrollView || isAdapterContainer(vg)) {
                    break;
                }
                int running = 0;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View child = vg.getChildAt(i);
                    if (child.getVisibility() == View.GONE) {
                        if (isHandled(child)) {
                            running += child.getHeight();
                        }
                        continue;
                    }
                    if (running > 0 && child.getTranslationY() != -running) {
                        child.setTranslationY(-running);
                    }
                    running += subtreeDeadHeight(child, 0);
                }
                p = vg.getParent();
                levels++;
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "reassertShift error", t);
        }
    }

    /** 我方隐藏造成的子树死区总高度（限深；复用容器子树整棵跳过） */
    private int subtreeDeadHeight(View v, int depth) {
        if (v == null || depth > 8 || isAdapterContainer(v)) {
            return 0;
        }
        int dead = 0;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c.getVisibility() == View.GONE) {
                    if (isHandled(c)) {
                        dead += c.getHeight();
                    }
                } else {
                    dead += subtreeDeadHeight(c, depth + 1);
                }
            }
        }
        return dead;
    }

    /** 复用型容器（子视图会被框架回收复用）：位移和隐藏统计一律跳过 */
    private boolean isAdapterContainer(View v) {
        if (v instanceof AdapterView) {
            return true;
        }
        String name = v.getClass().getName();
        return name.contains("RecyclerView") || name.contains("ViewPager");
    }

    /** 子树是否含指定文案（限深 + GONE 剪枝 + 零分配匹配） */
    private boolean subtreeHasText(View v, String kw, int depth, int max) {
        if (v == null || depth > max || v.getVisibility() == View.GONE) {
            return false;
        }
        if (v instanceof TextView) {
            return csContains(((TextView) v).getText(), kw);
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (subtreeHasText(vg.getChildAt(i), kw, depth + 1, max)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ===================== 设备页红点（底部tab + 主页系统设置入口） =====================

    private void hookPowerManagerBatteryOpt(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("PowerManager.isIgnoringBatteryOptimizations (device red dot)", () -> {
            Class<?> pmCls = loadClass(cl, cache, "android.os.PowerManager");
            Method m = pmCls.getMethod("isIgnoringBatteryOptimizations", String.class);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(FLAG_DEVICE_RED_DOT)) {
                    return chain.proceed();
                }
                return true;
            });
        });
    }

    private void hookFaceHelperRedDots(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("FaceHelperImpl red dots", () -> {
            Class<?> face = loadClass(cl, cache, "com.xiaomi.fitness.watch.face.export.FaceHelperImpl");
            for (String name : new String[]{"getFaceEntranceRedPoint", "getFaceEntranceOperationRedPoint"}) {
                final String methodName = name;
                tryHook("FaceHelperImpl." + methodName + " (device red dot)", () -> {
                    Method m = face.getDeclaredMethod(methodName, String.class);
                    m.setAccessible(true);
                    hook(m).intercept(chain -> {
                        if (!isEnabled(FLAG_DEVICE_RED_DOT)) {
                            return chain.proceed();
                        }
                        return false;
                    });
                });
            }
        });
    }

    // ===================== 表盘自动导出（实验，P3 后台线程 + O(N) 直接读取） =====================

    /** 表盘自动导出是否开启（独立开关，默认关；要求总开关同时开启） */
    private boolean faceExport() {
        return isEnabled(FLAG_FACE_EXPORT);
    }

    /** 懒创建单线程 daemon ExecutorService，彻底消除主线程重型 I/O 阻塞 */
    private volatile ExecutorService mExportExecutor;

    private ExecutorService exportExecutor() {
        ExecutorService exec = mExportExecutor;
        if (exec == null) {
            synchronized (this) {
                exec = mExportExecutor;
                if (exec == null) {
                    exec = Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "AdAway-FaceExport");
                        t.setDaemon(true);
                        return t;
                    });
                    mExportExecutor = exec;
                }
            }
        }
        return exec;
    }

    /** 本进程已导出的新 ID（同进程去重；同步容器） */
    private final Set<String> exportedFaces = Collections.synchronizedSet(new HashSet<>());

    /** 最近一次推送发起时间（ms），清理时 15 分钟内有推送则跳过 */
    private volatile long mLastPushMillis;

    /** 自定义 ID 前缀（导出时 12→19），清理保护只保这个号段 */
    private static final String CUSTOM_FACE_PREFIX = "19";

    private void hookFaceExport(ClassLoader cl, Map<String, Class<?>> cache) {
        hookFaceCleanupProtect(cl, cache);
        String[] impls = new String[]{
                "com.xiaomi.fitness.watch.face.install.FaceInstallBleImpl",
                "com.xiaomi.fitness.watch.face.install.FaceInstallHuamiImpl"};
        for (String clsName : impls) {
            tryHook(clsName + ".doInstall (face export)", () -> {
                Class<?> clazz = loadClass(cl, cache, clsName);
                Class<?> cb = loadClass(cl, cache,
                        "com.xiaomi.fitness.watch.face.install.FaceInstallPushCallback");
                Method m = resolveDoInstall(clazz, cb);
                if (m == null) {
                    throw new NoSuchMethodException(clsName + ".doInstall");
                }
                m.setAccessible(true);
                hook(m).intercept(chain -> {
                    try {
                        if (faceExport()) {
                            mLastPushMillis = System.currentTimeMillis();
                            exportExecutor().execute(this::exportCachedFaces);
                            scheduleExportScan();
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "face export failed (non-fatal)", t);
                    }
                    return chain.proceed();
                });
            });
        }
        for (String clsName : impls) {
            tryHook(clsName + ".preInstall (face export)", () -> {
                Class<?> clazz = loadClass(cl, cache, clsName);
                Method m = resolvePreInstall(clazz);
                if (m == null) {
                    throw new NoSuchMethodException(clsName + ".preInstall");
                }
                m.setAccessible(true);
                hook(m).intercept(chain -> {
                    try {
                        if (faceExport()) {
                            mLastPushMillis = System.currentTimeMillis();
                            exportExecutor().execute(this::exportCachedFaces);
                            scheduleExportScan();
                        }
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "face export failed (non-fatal)", t);
                    }
                    return chain.proceed();
                });
            });
        }
    }

    private Method resolvePreInstall(Class<?> clazz) {
        Class<?>[] leading = new Class[]{String.class, String.class, long.class, long.class,
                boolean.class, String.class, String.class, Integer.class};
        for (Method cand : clazz.getDeclaredMethods()) {
            if (!"preInstall".equals(cand.getName())) {
                continue;
            }
            Class<?>[] ps = cand.getParameterTypes();
            if (ps.length != 9) {
                continue;
            }
            boolean ok = true;
            for (int i = 0; i < leading.length; i++) {
                if (ps[i] != leading[i]) {
                    ok = false;
                    break;
                }
            }
            if (!ok) {
                continue;
            }
            if (ps[8].getName().contains("unction3")) {
                log(Log.INFO, TAG, "resolved: " + clazz.getSimpleName() + ".preInstall");
                return cand;
            }
        }
        return null;
    }

    private Method resolveDoInstall(Class<?> clazz, Class<?> cb) {
        try {
            return clazz.getDeclaredMethod("doInstall", String.class, String.class,
                    Integer.class, cb);
        } catch (NoSuchMethodException e) {
            // fall through
        }
        for (Method cand : clazz.getDeclaredMethods()) {
            if ("doInstall".equals(cand.getName())
                    && cand.getParameterTypes().length == 4) {
                log(Log.INFO, TAG, "resolved: " + clazz.getSimpleName() + ".doInstall");
                return cand;
            }
        }
        return null;
    }

    private String remapFaceId(String faceId) {
        if (faceId != null && faceId.length() == 12) {
            return CUSTOM_FACE_PREFIX + faceId.substring(2);
        }
        return null;
    }

    private void hookFaceCleanupProtect(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("cleanup protect", () -> {
            Class<?> clazz = loadClass(cl, cache,
                    "com.xiaomi.fitness.watch.face.export.FaceHelperImpl");
            hookCleanupMethod(clazz, "removeUnavailableFaces",
                    new Class[]{List.class, List.class, List.class});
            hookCleanupMethod(clazz, "removeUnavailableFacesByGroup",
                    new Class[]{List.class, int.class});
        });
    }

    @SuppressWarnings("unchecked")
    private void hookCleanupMethod(Class<?> clazz, String name, Class<?>[] params) throws Throwable {
        Method m = clazz.getDeclaredMethod(name, params);
        m.setAccessible(true);
        final boolean withGroup = params.length == 2;
        hook(m).intercept(chain -> {
            if (!faceExport()) {
                return chain.proceed();
            }
            List<String> ids = (List<String>) chain.getArg(0);
            List<String> kept = filterCustomFaces(ids);
            if (kept.isEmpty()) {
                log(Log.INFO, TAG, "cleanup protect: all skipped (" + name + ")");
                return null;
            }
            if (ids == null || kept.size() != ids.size()) {
                log(Log.INFO, TAG, "cleanup protect: filtered=" + kept);
                if (withGroup) {
                    return chain.proceed(new Object[]{kept, chain.getArg(1)});
                }
                return chain.proceed(new Object[]{kept, chain.getArg(1), chain.getArg(2)});
            }
            return chain.proceed();
        });
        log(Log.INFO, TAG, "hooked: FaceHelperImpl." + name + " (cleanup protect)");
    }

    private List<String> filterCustomFaces(List<String> ids) {
        List<String> kept = new ArrayList<>();
        if (ids == null) {
            return kept;
        }
        for (String id : ids) {
            if (id != null && id.length() == 12 && id.startsWith(CUSTOM_FACE_PREFIX)) {
                log(Log.INFO, TAG, "cleanup protect: keep " + id);
                continue;
            }
            kept.add(id);
        }
        return kept;
    }

    /**
     * 全量扫描导出（始终在后台单线程执行）：
     * 单次扫描复用 relPath 与 markedBefore 快照，并直接将 faceDir 传给 exportFace，
     * 彻底消除 O(N²) 根目录递归扫描。
     */
    private void exportCachedFaces() {
        if (!faceExport()) {
            return;
        }
        try {
            final String relPath = exportPath();
            consumeExportResetToken(relPath);
            File root = watchFaceRoot();
            if (root == null) {
                return;
            }
            File[] dids = root.listFiles();
            if (dids == null) {
                return;
            }
            int found = 0;
            int fresh = 0;
            int cleaned = 0;
            Set<String> markedBefore = snapshotExportedMarks(relPath);
            for (File did : dids) {
                if (!did.isDirectory()) {
                    continue;
                }
                File[] faces = did.listFiles();
                if (faces == null) {
                    continue;
                }
                for (File face : faces) {
                    if (!face.isDirectory()) {
                        continue;
                    }
                    found++;
                    if (exportFace(face, relPath, markedBefore)) {
                        fresh++;
                    } else if (cleanOldBin(face, markedBefore)) {
                        cleaned++;
                    }
                }
            }
            log(Log.INFO, TAG, "export scan done: fresh=" + fresh + " found=" + found
                    + " cleaned=" + cleaned);
            notifyExportResult(fresh, found, cleaned, relPath);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "export scan error", t);
        }
    }

    private static final String PREF_EXPORTED_IDS = "exported_face_ids";
    private static final String PREF_EXPORTED_ID_SET = "exported_face_id_set";
    private static final String PREF_EXPORTED_LOCATION = "exported_face_location";
    private static final String PREF_EXPORT_RESET_SEEN = "export_reset_seen";
    private static final String DEFAULT_EXPORT_PATH = "Download";
    private static final String[] ALLOWED_EXPORT_ROOTS = {"Download", "Documents"};

    private String exportPath() {
        String v = mPrefs == null ? null : mPrefs.getString(Prefs.KEY_EXPORT_PATH, DEFAULT_EXPORT_PATH);
        if (v == null) {
            return DEFAULT_EXPORT_PATH;
        }
        v = v.trim().replace("\\", "/");
        StringBuilder sb = new StringBuilder();
        for (String seg : v.split("/")) {
            String s = seg.trim();
            if (s.isEmpty() || s.equals(".") || s.equals("..")) {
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
        String root = out.split("/")[0];
        boolean rootOk = false;
        for (String allowed : ALLOWED_EXPORT_ROOTS) {
            if (allowed.equals(root)) {
                rootOk = true;
                break;
            }
        }
        if (!rootOk) {
            log(Log.WARN, TAG, "export root not allowed: " + root + ", falling back to "
                    + DEFAULT_EXPORT_PATH);
            return DEFAULT_EXPORT_PATH;
        }
        String[] parts = out.split("/");
        if (parts.length > 6) {
            StringBuilder trimmed = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                if (i > 0) {
                    trimmed.append('/');
                }
                trimmed.append(parts[i]);
            }
            out = trimmed.toString();
        }
        return out;
    }

    private void consumeExportResetToken(String relPath) {
        try {
            SharedPreferences sp = exportPrefs();
            if (sp == null) {
                return;
            }
            int token = mPrefs == null ? 0 : mPrefs.getInt(Prefs.KEY_EXPORT_RESET_TOKEN, 0);
            int seen = sp.getInt(PREF_EXPORT_RESET_SEEN, 0);
            if (token == seen) {
                return;
            }
            sp.edit().remove(PREF_EXPORTED_ID_SET).remove(PREF_EXPORTED_IDS)
                    .putInt(PREF_EXPORT_RESET_SEEN, token).apply();
            synchronized (exportedFaces) {
                exportedFaces.clear();
            }
            log(Log.INFO, TAG, "export marks reset for new location: " + relPath);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "reset export marks failed", t);
        }
    }

    private SharedPreferences exportPrefs() {
        Context ctx = targetContext();
        if (ctx == null) {
            return null;
        }
        return ctx.getSharedPreferences("adaway_face_export", Context.MODE_PRIVATE);
    }

    private void markExported(String newId, String relPath) {
        try {
            SharedPreferences sp = exportPrefs();
            if (sp == null || newId == null) {
                return;
            }
            Set<String> set = new HashSet<>(snapshotExportedMarks(relPath));
            if (!set.add(newId)) {
                return;
            }
            sp.edit().putStringSet(PREF_EXPORTED_ID_SET, set)
                    .putString(PREF_EXPORTED_LOCATION, relPath)
                    .remove(PREF_EXPORTED_IDS).apply();
            log(Log.INFO, TAG, "marked exported: " + newId);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "mark exported failed", t);
        }
    }

    private Set<String> snapshotExportedMarks(String relPath) {
        Set<String> set = new HashSet<>();
        try {
            SharedPreferences sp = exportPrefs();
            if (sp == null) {
                return set;
            }
            String markedAt = sp.getString(PREF_EXPORTED_LOCATION, null);
            if (markedAt != null && !markedAt.equals(relPath)) {
                log(Log.INFO, TAG, "export location changed (" + markedAt + " -> "
                        + relPath + "), marks treated as empty");
                return set;
            }
            Set<String> saved = sp.getStringSet(PREF_EXPORTED_ID_SET, null);
            if (saved != null) {
                set.addAll(saved);
            }
            String csv = sp.getString(PREF_EXPORTED_IDS, "");
            if (csv != null && !csv.isEmpty()) {
                for (String s : csv.split(",")) {
                    if (s != null && !s.isEmpty()) {
                        set.add(s);
                    }
                }
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "snapshot marks failed", t);
        }
        return set;
    }

    private boolean cleanOldBin(File faceDir, Set<String> markedBefore) {
        try {
            if (faceDir == null || !faceDir.isDirectory()) {
                return false;
            }
            String newId = remapFaceId(faceDir.getName());
            if (newId == null || !markedBefore.contains(newId)) {
                return false;
            }
            long now = System.currentTimeMillis();
            if (now - mLastPushMillis < 15L * 60 * 1000) {
                return false;
            }
            if (faceDir.lastModified() >= now - 60L * 1000) {
                return false;
            }
            if (deleteRecursive(faceDir)) {
                log(Log.INFO, TAG, "cache cleaned: " + faceDir.getAbsolutePath());
                return true;
            }
            return false;
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "cache clean error", t);
            return false;
        }
    }

    private boolean deleteRecursive(File f) {
        boolean ok = true;
        try {
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) {
                    for (File k : kids) {
                        ok = deleteRecursive(k) && ok;
                    }
                }
            }
            return f.delete() && ok;
        } catch (Throwable t) {
            return false;
        }
    }

    private void notifyExportResult(int fresh, int found, int cleaned, String relPath) {
        try {
            String title;
            String text;
            String tail = cleaned > 0 ? "；顺手清了 " + cleaned + " 个旧缓存" : "";
            if (fresh > 0) {
                title = "表盘导出成功";
                text = "新增 " + fresh + " 张 → " + relPath + "/，去第三方软件导入开刷" + tail;
            } else {
                title = "表盘导出";
                text = "无新增（缓存 " + found + " 张均已导出），试用新表盘后再来" + tail;
            }
            notifyExport(title, text);
            toastResult(text);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "notify failed", t);
        }
    }

    /** Toast 切回共享 MAIN_HANDLER */
    private void toastResult(final String text) {
        try {
            MAIN_HANDLER.post(() -> {
                try {
                    Context ctx = targetContext();
                    if (ctx == null) {
                        return;
                    }
                    Toast.makeText(ctx, text, Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "toast failed", t);
                }
            });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "toast failed", t);
        }
    }

    private void notifyExport(String title, String text) {
        try {
            Context ctx = targetContext();
            if (ctx == null) {
                return;
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            String ch = "face_export";
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel c = new NotificationChannel(
                        ch, "表盘导出", NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(c);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, ch)
                    : new Notification.Builder(ctx);
            b.setContentTitle(title).setContentText(text)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setAutoCancel(true);
            nm.notify(0xface, b.build());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "notify failed", t);
        }
    }

    /** 延迟 5 秒后在后台单线程执行扫盘 */
    private void scheduleExportScan() {
        if (!faceExport()) {
            return;
        }
        try {
            MAIN_HANDLER.postDelayed(() -> {
                if (faceExport()) {
                    exportExecutor().execute(this::exportCachedFaces);
                }
            }, 5000L);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "export schedule error", t);
        }
    }

    /**
     * 导出单张表盘：直接在已知 faceDir 内定位 resource.bin（O(1)/浅层），
     * 消除原先从 watchFaceRoot() 开始的 O(N²) 重复全树递归。
     */
    private boolean exportFace(File faceDir, String relPath, Set<String> markedBefore) {
        String faceId = faceDir.getName();
        String newId = remapFaceId(faceId);
        if (newId == null) {
            return false;
        }
        synchronized (exportedFaces) {
            if (exportedFaces.contains(newId)) {
                markExported(newId, relPath);
                return false;
            }
            exportedFaces.add(newId);
        }
        if (markedBefore.contains(newId)) {
            return false;
        }
        File src = findFaceBinInDir(faceDir, 0);
        if (src == null) {
            log(Log.ERROR, TAG, "face export skip: bin not found id=" + faceId);
            return false;
        }
        try {
            byte[] data = readAll(src);
            byte[] oldB = faceId.getBytes(StandardCharsets.US_ASCII);
            byte[] newB = newId.getBytes(StandardCharsets.US_ASCII);
            int replaced = replaceAll(data, oldB, newB);
            if (replaced == 0) {
                log(Log.ERROR, TAG, "face export skip: id not in bin");
                return false;
            }
            String faceName = readFaceName(src);
            String fileName = (faceName != null ? faceName + "_" + newId : "face_" + newId) + ".bin";
            Object uri = writeToDownload(fileName, data, relPath);
            if (uri == null) {
                markExported(newId, relPath);
                return false;
            }
            markExported(newId, relPath);
            log(Log.INFO, TAG, "face exported: " + faceId + " -> " + newId
                    + " (" + replaced + "x, " + data.length + "B) -> " + uri);
            return true;
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "face export error", t);
            return false;
        }
    }

    /** 仅在单个表盘目录 faceDir 内部查找 resource.bin（直达优先，最多向下 2 层） */
    private File findFaceBinInDir(File dir, int depth) {
        if (dir == null || depth > 2 || !dir.isDirectory()) {
            return null;
        }
        File direct = new File(dir, "resource.bin");
        if (direct.isFile()) {
            return direct;
        }
        File[] kids = dir.listFiles();
        if (kids == null) {
            return null;
        }
        for (File k : kids) {
            if (k.isDirectory()) {
                File hit = findFaceBinInDir(k, depth + 1);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    private String readFaceName(File bin) {
        try {
            File parent = bin.getParentFile();
            if (parent == null) {
                return null;
            }
            File xml = new File(parent, "description.xml");
            if (!xml.isFile() || xml.length() <= 0 || xml.length() > 65536) {
                return null;
            }
            byte[] buf = readAll(xml);
            String s = new String(buf, StandardCharsets.UTF_8);
            int a = s.indexOf("<name>");
            if (a < 0) {
                return null;
            }
            int b = s.indexOf("</name>", a);
            if (b < 0) {
                return null;
            }
            String name = s.substring(a + 6, b).trim();
            if (name.isEmpty()) {
                return null;
            }
            StringBuilder sb = new StringBuilder(name.length());
            for (int i = 0; i < name.length(); i++) {
                char ch = name.charAt(i);
                if (ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?'
                        || ch == '"' || ch == '<' || ch == '>' || ch == '|') {
                    sb.append('_');
                } else {
                    sb.append(ch);
                }
            }
            String clean = sb.toString().trim();
            return clean.isEmpty() ? null : clean;
        } catch (Throwable t) {
            return null;
        }
    }

    private byte[] readAll(File f) throws Throwable {
        FileInputStream in = new FileInputStream(f);
        try {
            long len = f.length();
            if (len <= 0 || len > 64 * 1024 * 1024) {
                throw new RuntimeException("bad size: " + len);
            }
            byte[] buf = new byte[(int) len];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            if (off != buf.length) {
                throw new RuntimeException("short read");
            }
            return buf;
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private int replaceAll(byte[] data, byte[] oldB, byte[] newB) {
        int count = 0;
        outer:
        for (int i = 0; i + oldB.length <= data.length; i++) {
            for (int j = 0; j < oldB.length; j++) {
                if (data[i + j] != oldB[j]) {
                    continue outer;
                }
            }
            System.arraycopy(newB, 0, data, i, newB.length);
            count++;
            i += oldB.length - 1;
        }
        return count;
    }

    private Uri collectionFor(String relPath) {
        return MediaStore.Files.getContentUri("external");
    }

    private Object writeToDownload(String fileName, byte[] data, String relPath) throws Throwable {
        Context ctx = targetContext();
        if (ctx == null) {
            throw new RuntimeException("target context null");
        }
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = ctx.getContentResolver();
            Uri coll = collectionFor(relPath);
            Cursor c = null;
            try {
                c = cr.query(coll, new String[]{"_id"},
                        "_display_name=? AND relative_path=?",
                        new String[]{fileName, relPath}, null);
                if (c != null && c.moveToFirst()) {
                    log(Log.INFO, TAG, "face export skip: already in " + relPath);
                    return null;
                }
            } finally {
                if (c != null) {
                    try {
                        c.close();
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
            }
            ContentValues cv = new ContentValues();
            cv.put("_display_name", fileName);
            cv.put("mime_type", "application/octet-stream");
            cv.put("relative_path", relPath);
            Uri uri = cr.insert(coll, cv);
            if (uri == null) {
                throw new RuntimeException("mediastore insert null: " + relPath);
            }
            OutputStream out = null;
            try {
                out = cr.openOutputStream(uri);
                if (out == null) {
                    throw new RuntimeException("open stream null");
                }
                out.write(data);
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
            }
            return uri;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS).getParentFile(), relPath);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            log(Log.ERROR, TAG, "export dir create failed: " + dir.getAbsolutePath());
        }
        File out = new File(dir, fileName);
        if (out.isFile()) {
            log(Log.INFO, TAG, "face export skip: already in " + relPath);
            return null;
        }
        FileOutputStream fos = new FileOutputStream(out);
        try {
            fos.write(data);
        } finally {
            try {
                fos.close();
            } catch (Throwable ignored) {
                // ignore
            }
        }
        return out.getAbsolutePath();
    }

    // ===================== 反 hook 检测 =====================

    private void hookSensorHelper(ClassLoader cl, Map<String, Class<?>> cache) {
        String clsName = "com.xiaomi.verificationsdk.internal.SensorHelper";
        tryHook(clsName + ".A/.D", () -> {
            Class<?> clazz = loadClass(cl, cache, clsName);
            for (String name : new String[]{"A", "D"}) {
                final String methodName = name;
                tryHook(clsName + "." + methodName, () -> {
                    Method m = clazz.getDeclaredMethod(methodName);
                    m.setAccessible(true);
                    hook(m).intercept(chain -> {
                        if (!isEnabled(FLAG_ANTI_DETECT)) {
                            return chain.proceed();
                        }
                        return 0;
                    });
                });
            }
        });
    }

    // ===================== 应用更新弹窗 =====================

    private void hookAppUpdateDialog(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("AppUpgradeUtil.showUpdateDialogIfNeed (app update dialog)", () -> {
            Class<?> clazz = loadClass(cl, cache, "com.mi.health.appupgrade.AppUpgradeUtil");
            Class<?> fm = loadClass(cl, cache, "androidx.fragment.app.FragmentManager");
            Class<?> result = loadClass(cl, cache, "com.mi.health.appupgrade.model.AppUpgradeResult");
            Method m = clazz.getDeclaredMethod("showUpdateDialogIfNeed", fm, result, boolean.class);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(FLAG_APP_UPDATE)) {
                    return chain.proceed();
                }
                if (debugLog()) {
                    log(Log.INFO, TAG, "app update dialog blocked");
                }
                return null;
            });
        });
    }

    // ===================== 会员推广弹窗 =====================

    private void hookVipPopup(ClassLoader cl, Map<String, Class<?>> cache) {
        tryHook("MembershipDialogManager.showMembershipExpiredFaceDialog (vip popup)", () -> {
            Class<?> clazz = loadClass(cl, cache,
                    "com.xiaomi.fitness.membership.dialog.MembershipDialogManager");
            Class<?> fa = loadClass(cl, cache, "androidx.fragment.app.FragmentActivity");
            Class<?> data = loadClass(cl, cache,
                    "com.xiaomi.fitness.membership.export.data.VipExpiredFaceData");
            Class<?> fn0 = loadClass(cl, cache, "kotlin.jvm.functions.Function0");
            try {
                Method inv = fn0.getMethod("invoke");
                inv.setAccessible(true);
                mFunction0Invoke = inv;
            } catch (Throwable t) {
                log(Log.WARN, TAG, "cache Function0.invoke deferred: " + t.getMessage());
            }
            Method m = clazz.getDeclaredMethod("showMembershipExpiredFaceDialog", fa, data, fn0);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!isEnabled(FLAG_VIP_POPUP)) {
                    return chain.proceed();
                }
                invokeDismissCallback(chain.getArg(2), fn0);
                if (debugLog()) {
                    log(Log.INFO, TAG, "vip popup blocked");
                }
                return null;
            });
        });
    }

    /** 反射调用缓存的 Function0.invoke()，继续后续勋章流程 */
    private void invokeDismissCallback(Object fn, Class<?> fn0) {
        if (fn == null) {
            return;
        }
        try {
            Method inv = mFunction0Invoke;
            if (inv == null || !inv.getDeclaringClass().isInstance(fn)) {
                Class<?> targetCls = fn0 != null ? fn0 : fn.getClass();
                try {
                    inv = targetCls.getMethod("invoke");
                } catch (NoSuchMethodException e) {
                    for (Method cand : targetCls.getMethods()) {
                        if (cand.getParameterTypes().length == 0) {
                            inv = cand;
                            break;
                        }
                    }
                }
                if (inv != null) {
                    inv.setAccessible(true);
                    mFunction0Invoke = inv;
                }
            }
            if (inv != null) {
                inv.invoke(fn);
                return;
            }
            log(Log.ERROR, TAG, "dismiss callback: no zero-arg method on "
                    + (fn0 != null ? fn0.getName() : fn.getClass().getName()));
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "dismiss callback failed", t);
        }
    }

    // ===================== 手环 / 手机勿扰同步 =====================

    /** 勿扰同步是否开启（独立开关，默认关；按约定不受总开关约束） */
    private boolean dndSync() {
        return isFlagOn(FLAG_DND_SYNC);
    }

    private void hookDndSync(ClassLoader cl, Map<String, Class<?>> cache) {
        String prefCls = "com.xiaomi.fitness.devicesettings.utils.DeviceSettingsPreference";
        String zenCls = "com.xiaomi.fitness.devicesettings.utils.ZenUtils";

        // 1) 解除 Android 15+ 的硬开关
        tryHook(zenCls + ".isSupportZenMode (dnd support on)", () -> {
            Class<?> clazz = loadClass(cl, cache, zenCls);
            mZenUtilsClass = clazz;
            Class<?> deviceModel = loadClass(cl, cache,
                    "com.xiaomi.fitness.device.manager.export.WearableDeviceModel");
            Method m = clazz.getDeclaredMethod("isSupportZenMode", deviceModel);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!dndSync()) {
                    return chain.proceed();
                }
                return true;
            });
        });

        // 2) 读路径：让 App 认为「勿扰同步」已开启
        tryHook(prefCls + ".isZenModeOpen (dnd sync on)", () -> {
            Class<?> clazz = loadClass(cl, cache, prefCls);
            Method m = clazz.getDeclaredMethod("isZenModeOpen", String.class);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (!dndSync()) {
                    return chain.proceed();
                }
                return true;
            });
        });

        // 3) 写路径：吞掉「关闭」写入，避免被回写成关
        tryHook(prefCls + ".isZenModeOpen(did,false) (dnd sync keep-on)", () -> {
            Class<?> clazz = loadClass(cl, cache, prefCls);
            Method m = clazz.getDeclaredMethod("isZenModeOpen", String.class, boolean.class);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                if (dndSync() && Boolean.FALSE.equals(chain.getArg(1))) {
                    if (debugLog()) {
                        log(Log.INFO, TAG, "dnd sync: blocked turn-off");
                    }
                    return null;
                }
                return chain.proceed();
            });
        });

        // 4) 预加载 ZenModeSyncHelper（initialize=false），实际观察者补挂与权限日志在 FitnessApp.onCreate 后执行
        try {
            if (mZenUtilsClass == null) {
                mZenUtilsClass = loadClass(cl, cache, zenCls);
            }
            mZenSyncHelperClass = loadClass(cl, cache,
                    "com.xiaomi.fitness.devicesettings.common.zenmode.ZenModeSyncHelper");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "dnd helper class preload failed: " + t.getMessage());
        }
    }

    private void scheduleDndObserverReregister(final Class<?> zenUtils, final Class<?> syncHelper) {
        try {
            MAIN_HANDLER.postDelayed(() -> {
                if (!dndSync()) {
                    return;
                }
                try {
                    Object instance = zenUtils.getField("INSTANCE").get(null);
                    if (instance == null) {
                        return;
                    }
                    try {
                        Method un = zenUtils.getDeclaredMethod("unRegisterZenListener");
                        un.setAccessible(true);
                        un.invoke(instance);
                    } catch (Throwable t) {
                        if (debugLog()) {
                            log(Log.INFO, TAG, "dnd unregister skipped: " + t.getMessage());
                        }
                    }
                    Method reg = zenUtils.getDeclaredMethod("registerZenListener");
                    reg.setAccessible(true);
                    reg.invoke(instance);
                    log(Log.INFO, TAG, "dnd sync: zen listener re-registered");
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "dnd listener re-register failed", t);
                }
                try {
                    Context ctx = targetContext();
                    Object helper = syncHelper.getField("INSTANCE").get(null);
                    Method pull = syncHelper.getDeclaredMethod("getDeviceZenRules", Context.class);
                    pull.setAccessible(true);
                    pull.invoke(helper, ctx);
                    log(Log.INFO, TAG, "dnd sync: pulled device zen rules");
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "dnd pull device rules failed", t);
                }
            }, 10000L);
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "dnd re-register schedule failed", t);
        }
    }

    /** 勿扰访问权限由系统校验，模块只能提示不能代办（在 FitnessApp.onCreate 后调用） */
    private void logDndPermission() {
        try {
            Context ctx = targetContext();
            if (ctx == null) {
                return;
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            boolean granted = nm != null && nm.isNotificationPolicyAccessGranted();
            log(Log.INFO, TAG, "dnd sync hooked, notification policy access granted=" + granted);
            if (!granted) {
                log(Log.WARN, TAG, "dnd sync needs DND access: grant it to Mi Fitness in system settings");
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "dnd permission check failed", t);
        }
    }
}

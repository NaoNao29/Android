package com.naonao.honorautorecord;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 王者荣耀「王者时刻」开局自动允许录屏 v1.1。
 *
 * 弹窗本身不是王者出的，是 Android 系统的 MediaProjection 授权弹窗。
 * AOSP 原版长这样：「投射/录制时显示敏感信息……」+「立即开始」按钮。
 * ColorOS 16（一加 15）把它改了：标题变成「要开始使用王者荣耀录制或投放吗？」
 * 还多了个「整个屏幕」下拉框，按钮变成「取消 / 开始」，类名和布局都跟 AOSP
 * 不一样——v1.0 只认 AOSP 的类名和按钮，所以在 ColorOS 上没命中，弹窗还在。
 *
 * v1.6：v1.5 的诊断日志破案了——
 * ① Dialog 类是 com.android.systemui.statusbar.phone.AlertDialogWithDelegate，
 * 就是 AOSP 的 delegate 弹窗；
 * ② getButton(BUTTON_POSITIVE) 拿到的按钮文案是空的！它根本不是界面上那个
 * 「开始」按钮，而是标准按钮栏里一个没用的空按钮，点了只会关弹窗、不授权，
 * 而且它的回调是 AlertController$1（只发 dismiss 消息）。
 * ③ Activity 的方法清单里既没有 onClick，也没有
 * grantMediaProjectionPermission，只有一个 ColorOS 的 getMediaProjectionExImpl()
 * 和一个 lambda——说明 ColorOS 改过授权流程，但 delegate 弹窗本身还是 AOSP 的。
 * 真正的「开始」按钮是 delegate 自己在布局里的那个，按 AOSP delegate 的写法
 * 是 dialog.findViewById(android.R.id.button1)。所以 v1.6 改成：先找 button1
 * 的真按钮（只点带「开始」字样的），再也不点空按钮；空按钮直接跳过、走文案扫描。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "HonorAutoRecord";

    // 王者荣耀国服包名
    private static final String TARGET_PKG = "com.tencent.tmgp.sgame";

    // 系统启动时通过 Intent 传包名的 extra（AOSP 新版走 system server 启动时用）
    private static final String EXTRA_REUSING =
            "android.media.projection.extra.PACKAGE_REUSING_GRANTED_CONSENT";

    // 各版本 / 各厂商可能用的类名，逐个试，哪个存在 hook 哪个（双保险）。
    // 日志已证实 ColorOS 16 上的实际类名是第三个（新包名）。
    private static final String[] CANDIDATES = {
            "com.android.systemui.mediaprojection.permission.MediaProjectionPermissionActivity",
            "com.android.systemui.media.MediaProjectionPermissionActivity",
            "com.android.systemui.screenrecord.MediaProjectionPermissionActivity",
            "com.oplus.systemui.media.MediaProjectionPermissionActivity",
            "com.oplusos.systemui.media.MediaProjectionPermissionActivity"
    };

    // 最近一次见到的录屏授权 Activity（onCreate 开始时就记下来，供
    // Dialog.show 的卡点直接调授权用——dialog 拿的是 application context，
    // 从 dialog 上反查不到 Activity）
    private static Activity sPermissionActivity = null;

    // 最近一次授权 Activity 的 setResult 结果码（-1=RESULT_OK 已授权，0=CANCELED）
    private static int sLastSetResult = Integer.MIN_VALUE;

    // v1.5：方法清单只打一次（每个 SystemUI 进程一次），免得每局都刷屏
    private static boolean sMethodsLogged = false;

    /** v1.5 诊断：把 Activity 及其父类的所有方法名打到日志里。 */
    private void logActivityMethods(Activity activity) {
        if (sMethodsLogged) {
            return;
        }
        sMethodsLogged = true;
        try {
            Class<?> c = activity.getClass();
            while (c != null && !c.getName().equals("java.lang.Object")) {
                XposedBridge.log(TAG + ": methods of " + c.getName());
                for (Method m : c.getDeclaredMethods()) {
                    StringBuilder sb = new StringBuilder("  ");
                    sb.append(m.getName()).append("(");
                    Class<?>[] ps = m.getParameterTypes();
                    for (int i = 0; i < ps.length; i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }
                        sb.append(ps[i].getSimpleName());
                    }
                    sb.append(")");
                    XposedBridge.log(TAG + sb.toString());
                }
                c = c.getSuperclass();
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": logActivityMethods failed " + t);
        }
    }

    /** v1.5 诊断：打 Dialog 的类名和正面按钮回调的真实类名。 */
    private void logDialogInfo(Dialog dialog) {
        try {
            XposedBridge.log(TAG + ": dialog class="
                    + dialog.getClass().getName());
            if (dialog instanceof AlertDialog) {
                Button btn = ((AlertDialog) dialog)
                        .getButton(DialogInterface.BUTTON_POSITIVE);
                if (btn != null) {
                    XposedBridge.log(TAG + ": positive button class="
                            + btn.getClass().getName()
                            + " text=" + btn.getText());
                    try {
                        Method getListenerInfo = View.class
                                .getDeclaredMethod("getListenerInfo");
                        getListenerInfo.setAccessible(true);
                        Object info = getListenerInfo.invoke(btn);
                        Field f = info.getClass()
                                .getDeclaredField("mOnClickListener");
                        f.setAccessible(true);
                        Object listener = f.get(info);
                        XposedBridge.log(TAG + ": positive button listener="
                                + (listener == null ? "null"
                                : listener.getClass().getName()));
                    } catch (Throwable t) {
                        XposedBridge.log(TAG
                                + ": get button listener failed " + t);
                    }
                } else {
                    XposedBridge.log(TAG + ": positive button is null");
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": logDialogInfo failed " + t);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // 只进 SystemUI，不进王者本身，不碰其他应用
        if (!"com.android.systemui".equals(lpparam.packageName)) {
            return;
        }
        XposedBridge.log(TAG + ": loaded in SystemUI v1.6");

        // 诊断：hook Activity.setResult，只记录屏授权 Activity 的结果码。
        // 下次日志里看到 -1 就是授权拿到了，0 就是授权没拿到。
        XC_MethodHook setResultHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Activity activity = (Activity) param.thisObject;
                    if (!activity.getClass().getName().toLowerCase()
                            .contains("mediaprojection")) {
                        return;
                    }
                    int code = (Integer) param.args[0];
                    Intent data = param.args.length > 1
                            ? (Intent) param.args[1] : null;
                    boolean hasProjection = data != null
                            && data.hasExtra(
                            "android.media.projection.extra.MEDIA_PROJECTION");
                    sLastSetResult = code;
                    XposedBridge.log(TAG + ": setResult code=" + code
                            + " hasProjection=" + hasProjection);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + ": setResult hook failed " + t);
                }
            }
        };
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "setResult",
                    int.class, Intent.class, setResultHook);
            XposedHelpers.findAndHookMethod(Activity.class, "setResult",
                    int.class, setResultHook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook setResult failed " + t);
        }

        // 0) 最早的卡点：任何 Dialog.show() 的瞬间就检查文案。弹窗 show 之后、
        //    第一帧画出来之前还有一个空档，在这里点「开始」就不会闪。
        //    只认文案同时含「王者荣耀」+「录制/投放」的弹窗，别的弹窗不动。
        try {
            XposedHelpers.findAndHookMethod(Dialog.class, "show",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Dialog dialog = (Dialog) param.thisObject;
                            try {
                                if (dialog.getWindow() == null) {
                                    return;
                                }
                                String text = collectText(
                                        dialog.getWindow().getDecorView());
                                if (text.contains("王者荣耀")
                                        && (text.contains("录制")
                                        || text.contains("投放"))) {
                                    XposedBridge.log(TAG
                                            + ": dialog.show matched, clicking now");
                                    // 先绕开按钮直接授权，不行再点按钮
                                    Activity target = sPermissionActivity;
                                    if (target != null
                                            && !tryDirectGrant(target)) {
                                        tryClickDialog(dialog);
                                    } else if (target == null) {
                                        tryClickDialog(dialog);
                                    }
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + ": dialog.show hook failed "
                                        + t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook Dialog.show failed " + t);
        }

        // 1) 兜底：hook 所有 Activity 的 onCreate / onResume，不认类名、只认文案。
        //    ColorOS 改了类名也能命中；普通 Activity 文案里没有「王者荣耀+录制」，
        //    扫一下就走，不影响性能。
        XC_MethodHook activityHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                // onCreate 一开始就把 Activity 记下来，供 Dialog.show 卡点用
                Activity activity = (Activity) param.thisObject;
                if (activity.getClass().getName().toLowerCase()
                        .contains("mediaprojection")) {
                    sPermissionActivity = activity;
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Activity activity = (Activity) param.thisObject;
                checkActivity(activity);
            }
        };
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onCreate",
                    Bundle.class, activityHook);
            XposedHelpers.findAndHookMethod(Activity.class, "onResume",
                    activityHook);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook Activity failed " + t);
        }

        // 2) 已知类名也显式 hook，双保险
        for (String className : CANDIDATES) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(className,
                        lpparam.classLoader);
                if (clazz == null) {
                    continue;
                }
                XposedHelpers.findAndHookMethod(clazz, "onCreate", Bundle.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                Activity activity = (Activity) param.thisObject;
                                onPermissionActivityCreated(activity);
                            }
                        });
                XposedBridge.log(TAG + ": hooked " + className);
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": hook failed " + className + " " + t);
            }
        }
    }

    /** 通用入口：onCreate / onResume 后都跑一次，文案命中才启动自动点循环。 */
    private void checkActivity(Activity activity) {
        try {
            String className = activity.getClass().getName();
            // 类名含 MediaProjection：直接认（再由调用方校验把关）
            if (className.toLowerCase().contains("mediaprojection")) {
                onPermissionActivityCreated(activity);
                return;
            }
            // 类名不认：等窗口出来后看文案——同时出现「王者荣耀」+「录制/投放」才认。
            // Dialog 刚弹出来文案可能还没 layout，400ms 后再看一次。
            Handler h = new Handler(Looper.getMainLooper());
            h.postDelayed(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                String text = collectText(activity.getWindow().getDecorView());
                if (text.contains("王者荣耀")
                        && (text.contains("录制") || text.contains("投放"))) {
                    XposedBridge.log(TAG + ": matched by text in " + className);
                    onPermissionActivityCreated(activity);
                }
            }, 400);
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": checkActivity failed " + t);
        }
    }

    private void onPermissionActivityCreated(Activity activity) {
        // 同一个 Activity 只启动一次循环，避免 onCreate + onResume 重复叠加
        Object started = XposedHelpers.getAdditionalInstanceField(activity,
                "honorAutoLoopStarted");
        if (Boolean.TRUE.equals(started)) {
            return;
        }
        XposedHelpers.setAdditionalInstanceField(activity,
                "honorAutoLoopStarted", Boolean.TRUE);

        String caller = getCallingPkg(activity);
        XposedBridge.log(TAG + ": projection dialog, caller=" + caller
                + " class=" + activity.getClass().getName());
        // 调用方校验：四路任一对上王者就放行；调用方明确是别的 app、且窗口里
        // 也没有「王者荣耀」字样，才跳过——防止误点其他应用的录屏授权。
        if (!TARGET_PKG.equals(caller)) {
            String text = collectText(activity.getWindow().getDecorView());
            if (!text.contains("王者荣耀")) {
                XposedBridge.log(TAG + ": not Honor of Kings, skip");
                return;
            }
        }
        // v1.5：先把真实方法名打出来，再走原来的流程
        logActivityMethods(activity);
        // v1.4：先绕开按钮直接授权——调 Activity 自己的授权方法，不依赖
        // 按钮的回调接线。成功就不用再点按钮、不用进循环。
        if (tryDirectGrant(activity)) {
            XposedBridge.log(TAG + ": direct grant ok");
            return;
        }
        // v1.2：先立刻试一次——这时还在 onCreate 之后、onResume 之前，窗口还没
        // 画第一帧，点掉就等于弹窗从没出现过。点不上再进循环兜底。
        if (tryAutoAllow(activity)) {
            XposedBridge.log(TAG + ": immediate click ok");
            return;
        }
        // 每 250ms 试一次、持续 5 秒：对话框可能是 onResume 后才建出来，
        // 按钮也可能晚于 Activity 出现，循环扫才稳。点上一次就停。
        Handler h = new Handler(Looper.getMainLooper());
        Runnable loop = new Runnable() {
            int left = 20;

            @Override
            public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                if (tryDirectGrant(activity)) {
                    XposedBridge.log(TAG + ": loop direct grant ok");
                    return;
                }
                if (tryAutoAllow(activity)) {
                    XposedBridge.log(TAG + ": loop click ok");
                    return;
                }
                if (--left > 0) {
                    h.postDelayed(this, 250);
                } else {
                    XposedBridge.log(TAG + ": give up after 5s");
                }
            }
        };
        h.postDelayed(loop, 200);
    }

    /**
     * 绕开按钮，直接调 Activity 自己的授权方法。返回 true 表示方法调通了
     * （不代表授权一定成功——成没成看 setResult hook 记下的结果码）。
     * 两条路：① onClick(dialog, BUTTON_POSITIVE)，就是标准正面按钮内部调的
     * 方法，不用任何模式常量；② grantMediaProjectionPermission(mode)，模式值
     * 从 ScreenShareOptionKt 反射取，取不到就跳过这条。
     */
    private boolean tryDirectGrant(Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return true;
        }
        // ① onClick(dialog, BUTTON_POSITIVE)
        try {
            Object dialog = null;
            try {
                dialog = XposedHelpers.getObjectField(activity, "mDialog");
            } catch (Throwable ignored) {
            }
            Method onClick = activity.getClass().getMethod("onClick",
                    DialogInterface.class, int.class);
            XposedBridge.log(TAG + ": invoke activity.onClick POSITIVE");
            onClick.invoke(activity,
                    dialog instanceof DialogInterface
                            ? (DialogInterface) dialog : null,
                    DialogInterface.BUTTON_POSITIVE);
            XposedBridge.log(TAG + ": direct grant via onClick invoked");
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": direct grant via onClick failed " + t);
        }
        // ② grantMediaProjectionPermission(mode)
        try {
            Class<?> kt = XposedHelpers.findClass(
                    "com.android.systemui.mediaprojection.permission"
                            + ".ScreenShareOptionKt",
                    activity.getClass().getClassLoader());
            int mode = kt.getField("ENTIRE_SCREEN").getInt(null);
            XposedBridge.log(TAG
                    + ": invoke grantMediaProjectionPermission(" + mode + ")");
            XposedHelpers.callMethod(activity,
                    "grantMediaProjectionPermission", mode);
            XposedBridge.log(TAG + ": direct grant via grant method invoked");
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": direct grant via grant method failed "
                    + t);
        }
        return false;
    }

    /** 文案是不是「开始」类的肯定词。空文案一定不是。 */
    private boolean isStartText(CharSequence t) {
        if (t == null) {
            return false;
        }
        String s = t.toString();
        return s.contains("开始") || s.contains("立即") || s.contains("允许")
                || s.toLowerCase().contains("start")
                || s.toLowerCase().contains("allow");
    }

    /** 直接对一个 Dialog 点「开始」：先找 delegate 的真按钮，再试标准正面按钮
     *（只点带字的，空按钮点了只关弹窗不授权），最后按文案扫。 */
    private boolean tryClickDialog(Dialog dialog) {
        // v1.5：先记下 Dialog 和按钮回调的真实身份，再点
        logDialogInfo(dialog);
        try {
            // ① delegate 的真开始按钮：dialog.findViewById(button1)，
            // 就是 delegate 自己在布局里找的那个「开始」。
            try {
                View start = dialog.findViewById(android.R.id.button1);
                if (start instanceof TextView) {
                    CharSequence t = ((TextView) start).getText();
                    XposedBridge.log(TAG + ": button1 view="
                            + start.getClass().getName() + " text=" + t);
                    if (isStartText(t) && start.isClickable()) {
                        XposedBridge.log(TAG
                                + ": click delegate start button");
                        start.performClick();
                        XposedBridge.log(TAG
                                + ": auto-allowed Honor of Kings");
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            // ② AlertDialog 标准正面按钮——只点带「开始」字样的；空按钮是摆设，
            // 点了只关弹窗、不授权，之前所有版本就是栽在这里。
            if (dialog instanceof AlertDialog) {
                Button btn = ((AlertDialog) dialog)
                        .getButton(DialogInterface.BUTTON_POSITIVE);
                if (btn != null) {
                    CharSequence t = btn.getText();
                    XposedBridge.log(TAG + ": alert positive button text="
                            + t);
                    if (isStartText(t)) {
                        XposedBridge.log(TAG
                                + ": click dialog positive button");
                        btn.performClick();
                        XposedBridge.log(TAG
                                + ": auto-allowed Honor of Kings");
                        return true;
                    }
                    XposedBridge.log(TAG
                            + ": alert positive button empty, skip");
                }
            }
            // ③ 按文案扫
            if (dialog.getWindow() != null) {
                View target = findStartView(dialog.getWindow().getDecorView());
                if (target != null) {
                    XposedBridge.log(TAG + ": click dialog view by text");
                    target.performClick();
                    XposedBridge.log(TAG + ": auto-allowed Honor of Kings");
                    return true;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": tryClickDialog failed " + t);
        }
        return false;
    }

    private String getCallingPkg(Activity activity) {
        try {
            String calling = activity.getCallingPackage();
            if (calling != null) {
                return calling;
            }
        } catch (Throwable ignored) {
        }
        try {
            Object field = XposedHelpers.getObjectField(activity, "mPackageName");
            if (field instanceof String) {
                return (String) field;
            }
        } catch (Throwable ignored) {
        }
        try {
            Intent intent = activity.getIntent();
            if (intent != null) {
                String extra = intent.getStringExtra(EXTRA_REUSING);
                if (extra != null) {
                    return extra;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 试一次自动允许：勾复选框 + 点「开始」。返回 true 表示点上了。 */
    private boolean tryAutoAllow(Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return true;
        }
        try {
            // 收集所有根视图：Activity 窗口 + Activity 里藏着的 Dialog（如 mDialog）
            java.util.List<View> roots = new java.util.ArrayList<>();
            try {
                roots.add(activity.getWindow().getDecorView());
            } catch (Throwable ignored) {
            }
            for (Field f : activity.getClass().getDeclaredFields()) {
                try {
                    if (Dialog.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Dialog d = (Dialog) f.get(activity);
                        if (d != null && d.getWindow() != null) {
                            roots.add(d.getWindow().getDecorView());
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            // 1. 先勾「不再询问 / 记住选择」，有这个框才勾，没有就跳过
            for (View root : roots) {
                checkRememberBox(root);
            }

            // 2. 拿 mDialog 走 tryClickDialog：先找 delegate 的真开始按钮，
            // 绝不点空的标准正面按钮（空按钮点了只关弹窗、不授权）。
            Object dialog = null;
            try {
                dialog = XposedHelpers.getObjectField(activity, "mDialog");
            } catch (Throwable ignored) {
            }
            if (dialog instanceof Dialog && tryClickDialog((Dialog) dialog)) {
                onClicked(activity);
                return true;
            }

            // 3. 兜底：扫整个窗口，找文案含「开始 / 立即 / 允许」的可点控件。
            //    ColorOS 的「开始」是自定义按钮，不走 AlertDialog 的正面按钮，
            //    所以按文案找；「取消」不含这些词，不会误点。
            for (View root : roots) {
                View target = findStartView(root);
                if (target != null) {
                    XposedBridge.log(TAG + ": click view by text");
                    target.performClick();
                    onClicked(activity);
                    return true;
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": autoAllow failed " + t);
        }
        return false;
    }

    /** 点成功后只记日志，不弹 Toast——用户要的就是开局什么都不弹。 */
    private void onClicked(Activity activity) {
        XposedBridge.log(TAG + ": auto-allowed Honor of Kings");
    }

    /** 把一棵视图树里所有 TextView / Button 的文案拼起来，用于认文案。 */
    private String collectText(View view) {
        StringBuilder sb = new StringBuilder();
        collectTextInto(view, sb);
        return sb.toString();
    }

    private void collectTextInto(View view, StringBuilder sb) {
        if (view == null) {
            return;
        }
        if (view instanceof TextView) {
            CharSequence t = ((TextView) view).getText();
            if (t != null) {
                sb.append(t);
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectTextInto(g.getChildAt(i), sb);
            }
        }
    }

    private void checkRememberBox(View view) {
        if (view == null) {
            return;
        }
        if (view instanceof CheckBox) {
            CheckBox cb = (CheckBox) view;
            if (!cb.isChecked()) {
                cb.setChecked(true);
                XposedBridge.log(TAG + ": checked remember box");
            }
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                checkRememberBox(g.getChildAt(i));
            }
        }
    }

    /** 找文案含「开始 / 立即 / 允许」的可点视图（Button、TextView 或其他可点控件）。 */
    private View findStartView(View view) {
        if (view == null) {
            return null;
        }
        if (view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            if (text != null) {
                String s = text.toString();
                if ((s.contains("开始") || s.contains("立即")
                        || s.contains("允许") || s.contains("Start")
                        || s.contains("Allow"))
                        && view.isClickable()) {
                    return view;
                }
            }
        } else if (view.isClickable()) {
            // 有些自定义按钮不是 TextView：看它的 contentDescription
            CharSequence desc = view.getContentDescription();
            if (desc != null) {
                String s = desc.toString();
                if (s.contains("开始") || s.contains("立即")
                        || s.contains("允许") || s.contains("Start")
                        || s.contains("Allow")) {
                    return view;
                }
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findStartView(g.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}

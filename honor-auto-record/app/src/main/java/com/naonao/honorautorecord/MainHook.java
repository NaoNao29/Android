package com.naonao.honorautorecord;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 王者荣耀「王者时刻」开局自动允许录屏。
 *
 * 弹窗本身不是王者出的，是 Android 系统的 MediaProjection 授权弹窗：
 * 「投射/录制时显示敏感信息，将开始截取您的屏幕上显示的所有内容。」
 * 王者每次开局要录制，都会调 MediaProjectionManager.createScreenCaptureIntent()，
 * 系统就弹出 com.android.systemui.media.MediaProjectionPermissionActivity。
 * AOSP 源码里这个 Activity 就是一个 AlertDialog，正面按钮是
 * R.string.media_projection_action_text（中文「立即开始」），点它才会
 * setResult(RESULT_OK) 并把 MediaProjection token 交回王者。
 * 所以 hook 点不在王者，而在 SystemUI，只对王者生效。
 *
 * 做法：SystemUI 里这个 Activity onCreate 之后，确认调用方是王者，
 * 先把对话框里的「不再询问 / 记住选择」复选框勾上（有的话），再自动点
 * 正面按钮。之后系统记住了永久授权，弹窗就不再出现；即使没记住，
 * 每局也会自动点掉，不用手动点。
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "HonorAutoRecord";

    // 王者荣耀国服包名
    private static final String TARGET_PKG = "com.tencent.tmgp.sgame";

    // 系统启动时通过 Intent 传包名的 extra（AOSP 新版走 system server 启动时用）
    private static final String EXTRA_REUSING =
            "android.media.projection.extra.PACKAGE_REUSING_GRANTED_CONSENT";

    // 各版本 / 各厂商可能用的类名，逐个试，哪个存在 hook 哪个
    private static final String[] CANDIDATES = {
            "com.android.systemui.media.MediaProjectionPermissionActivity",
            "com.android.systemui.screenrecord.MediaProjectionPermissionActivity",
            "com.oplus.systemui.media.MediaProjectionPermissionActivity",
            "com.oplusos.systemui.media.MediaProjectionPermissionActivity"
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // 只进 SystemUI，不进王者本身，不碰其他应用
        if (!"com.android.systemui".equals(lpparam.packageName)) {
            return;
        }

        for (String className : CANDIDATES) {
            try {
                Class<?> clazz = XposedHelpers.findClassIfExists(className, lpparam.classLoader);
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

    private void onPermissionActivityCreated(Activity activity) {
        String caller = getCallingPkg(activity);
        XposedBridge.log(TAG + ": MediaProjection dialog, caller=" + caller);
        // 只能确认是王者才自动允许，其他应用一律不动
        if (!TARGET_PKG.equals(caller)) {
            return;
        }
        // 对话框是 onCreate 里建的，刚建好按钮可能还没 layout，
        // 200 / 600 / 1200ms 各试一次，点上一次就停
        Handler h = new Handler(Looper.getMainLooper());
        for (int delay : new int[]{200, 600, 1200}) {
            h.postDelayed(() -> tryAutoAllow(activity), delay);
        }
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

    private boolean tryAutoAllow(Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return true;
        }
        try {
            // 1. 先勾「不再询问 / 记住选择」，有这个框才勾，没有就跳过
            View decor = activity.getWindow().getDecorView();
            checkRememberBox(decor);

            // 2. 拿 mDialog（AOSP 源码里的字段名），点它的正面按钮
            Object dialog = null;
            try {
                dialog = XposedHelpers.getObjectField(activity, "mDialog");
            } catch (Throwable ignored) {
            }
            if (dialog != null) {
                // 2a. AlertDialog.getButton(BUTTON_POSITIVE).performClick()
                try {
                    Method getButton = dialog.getClass().getMethod(
                            "getButton", int.class);
                    Object btn = getButton.invoke(dialog,
                            DialogInterface.BUTTON_POSITIVE);
                    if (btn instanceof Button) {
                        XposedBridge.log(TAG + ": click positive button");
                        ((Button) btn).performClick();
                        return true;
                    }
                } catch (Throwable ignored) {
                }
                // 2b. 直接调 Activity 自身的 onClick(dialog, BUTTON_POSITIVE)，
                //     AOSP 里这就是点「立即开始」走的路：setResult(RESULT_OK)+finish()
                try {
                    Method onClick = activity.getClass().getMethod(
                            "onClick", DialogInterface.class, int.class);
                    if (dialog instanceof DialogInterface) {
                        XposedBridge.log(TAG + ": invoke onClick POSITIVE");
                        onClick.invoke(activity, dialog,
                                DialogInterface.BUTTON_POSITIVE);
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }

            // 3. 兜底：扫整个窗口，找文案含「开始 / 立即 / 允许」的按钮点掉
            Button btn = findStartButton(decor);
            if (btn != null) {
                XposedBridge.log(TAG + ": click button by text: " + btn.getText());
                btn.performClick();
                return true;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": autoAllow failed " + t);
        }
        return false;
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

    private Button findStartButton(View view) {
        if (view == null) {
            return null;
        }
        if (view instanceof Button) {
            CharSequence text = ((Button) view).getText();
            if (text != null) {
                String s = text.toString();
                if (s.contains("开始") || s.contains("立即")
                        || s.contains("允许") || s.contains("Start")
                        || s.contains("Allow")) {
                    return (Button) view;
                }
            }
            return null;
        }
        if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                Button found = findStartButton(g.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}

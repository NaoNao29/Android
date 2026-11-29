package com.naonao.honorautorecord;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView tv = new TextView(this);
        tv.setTextSize(16);
        tv.setPadding(48, 48, 48, 48);
        tv.setText("王者录屏自动允许 v1.0\n\n"
                + "作用：王者荣耀开局要录「王者时刻」时，系统会弹录屏授权弹窗，"
                + "这个模块会自动点「立即开始」，并勾上「不再询问」（有的话），以后就不再弹了。\n\n"
                + "只对王者荣耀（com.tencent.tmgp.sgame）生效，其他应用的录屏弹窗不受影响。\n\n"
                + "启用步骤：\n"
                + "1. 在 LSPosed 里启用本模块\n"
                + "2. 作用域只勾「系统界面 / SystemUI」（com.android.systemui），不要勾王者\n"
                + "3. 重启手机（或重启 SystemUI）\n"
                + "4. 进王者开一局，看弹窗是不是自己消失了\n\n"
                + "如果还弹，把弹窗截图发来，按 ColorOS 16 的实际按钮文案再改。");
        setContentView(tv);
    }
}

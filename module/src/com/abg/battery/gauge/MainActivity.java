package com.abg.battery.gauge;

import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.Locale;

/**
 * Lightweight zero-dependency monitoring UI showing live calibrated vs raw kernel
 * percentage, internal OCV compensation, dynamic R0(T), learned capacity, and
 * the 21-point OCV-SOC curve directly from sticky ACTION_BATTERY_CHANGED extras.
 */
public final class MainActivity extends Activity {

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            handler.postDelayed(this, 2000L);
        }
    };

    private TextView badgeView;
    private TextView calBigView;
    private TextView rawBigView;
    private TextView socDetailView;
    private TextView telemetryView;
    private TextView learningView;
    private TextView ocvGridView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0F131A"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, dp(24), pad, dp(28));

        TextView title = makeText("双电芯电量校准", 22, "#F3F6FC", true);
        root.addView(title);

        badgeView = makeText("检测模块状态中...", 13, "#9BA6B8", false);
        badgeView.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.topMargin = dp(10);
        badgeLp.bottomMargin = dp(14);
        badgeView.setLayoutParams(badgeLp);
        badgeView.setBackground(makeCardBg("#1A2230", 12));
        root.addView(badgeView);

        // Card 1: Calibrated vs Raw %
        LinearLayout pctCard = makeCard();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setWeightSum(2f);

        LinearLayout leftCol = new LinearLayout(this);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        leftCol.setGravity(Gravity.CENTER_HORIZONTAL);
        leftCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        leftCol.addView(makeText("校准显示电量", 13, "#8FA0B8", false));
        calBigView = makeText("--%", 36, "#4ADE80", true);
        leftCol.addView(calBigView);

        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);
        rightCol.setGravity(Gravity.CENTER_HORIZONTAL);
        rightCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        rightCol.addView(makeText("内核原始电量", 13, "#8FA0B8", false));
        rawBigView = makeText("--%", 36, "#FBBF24", true);
        rightCol.addView(rawBigView);

        row.addView(leftCol);
        row.addView(rightCol);
        pctCard.addView(row);

        socDetailView = makeText("内部浮点 SOC: --", 13, "#B8C4D6", false);
        socDetailView.setGravity(Gravity.CENTER_HORIZONTAL);
        socDetailView.setPadding(0, dp(8), 0, 0);
        pctCard.addView(socDetailView);
        root.addView(pctCard);

        // Card 2: Live Electrical Telemetry
        LinearLayout teleCard = makeCard();
        teleCard.addView(makeCardHeader("实时电气与内阻补偿"));
        telemetryView = makeText("等待电池广播...", 14, "#DCE4F0", false);
        telemetryView.setLineSpacing(dp(4), 1.0f);
        teleCard.addView(telemetryView);
        root.addView(teleCard);

        // Card 3: Online Learning Progress
        LinearLayout learnCard = makeCard();
        learnCard.addView(makeCardHeader("在线自学习模型参数"));
        learningView = makeText("加载中...", 14, "#DCE4F0", false);
        learningView.setLineSpacing(dp(4), 1.0f);
        learnCard.addView(learningView);
        root.addView(learnCard);

        // Card 4: 21-point OCV-SOC Curve
        LinearLayout ocvCard = makeCard();
        ocvCard.addView(makeCardHeader("专属 OCV-SOC 电压曲线（0% → 100%）"));
        ocvGridView = makeText("", 12, "#CBD5E1", false);
        ocvGridView.setTypeface(Typeface.MONOSPACE);
        ocvGridView.setLineSpacing(dp(4), 1.0f);
        ocvCard.addView(ocvGridView);
        root.addView(ocvCard);

        TextView footer = makeText(
                "说明：本模块仅改写系统服务上报的显示电量，完全不修改内核驱动、快充协议与高低压保护。"
                        + "若需恢复原厂，只需在 LSPosed 取消勾选本模块并重启即可。",
                12, "#7C8798", false);
        footer.setPadding(dp(4), dp(4), dp(4), 0);
        root.addView(footer);

        scroll.addView(root);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(refreshTask);
        handler.post(refreshTask);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(refreshTask);
        super.onPause();
    }

    private void refreshUi() {
        Intent intent = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (intent == null) return;

        boolean active = intent.getBooleanExtra("abg_active", false);
        int intentLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int rawLevel = intent.getIntExtra("abg_raw_level", intentLevel);
        int calLevel = intent.getIntExtra("abg_cal_level", intentLevel);
        double soc = intent.getDoubleExtra("abg_soc", -1.0);
        int vocvMv = intent.getIntExtra("abg_vocv_mv", 0);
        int cur1xMa = intent.getIntExtra("abg_cur_ma", 0);
        double qEff1x = intent.getDoubleExtra("abg_q_eff_mah", 4722.42);
        double r0Cold = intent.getDoubleExtra("abg_r0_cold_mohm", 85.0);
        double r0Mid = intent.getDoubleExtra("abg_r0_mid_mohm", 85.95);
        double r0Warm = intent.getDoubleExtra("abg_r0_warm_mohm", 59.67);
        int r0Cnt = intent.getIntExtra("abg_r0_updates", 0);
        int qCnt = intent.getIntExtra("abg_q_updates", 0);
        int sessCnt = intent.getIntExtra("abg_sessions", 0);
        String ocvCsv = intent.getStringExtra("abg_ocv_csv");

        int voltMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        double tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0;
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);

        if (active) {
            badgeView.setText("● LSPosed 模块已激活（Hook system_server 运行中）");
            badgeView.setTextColor(Color.parseColor("#4ADE80"));
            badgeView.setBackground(makeCardBg("#132A20", 12));
            calBigView.setText(calLevel + "%");
            rawBigView.setText(rawLevel + "%");
            socDetailView.setText(soc >= 0.0
                    ? String.format(Locale.US, "内部连续精确 SOC：%.2f%%  （差值：%s%d%%）",
                    soc, (calLevel - rawLevel) >= 0 ? "+" : "", calLevel - rawLevel)
                    : "等待下一次电池状态刷新...");
        } else {
            badgeView.setText("○ 模块未激活：请在 LSPosed 勾选「系统框架 (android)」并重启手机");
            badgeView.setTextColor(Color.parseColor("#FBBF24"));
            badgeView.setBackground(makeCardBg("#2B2111", 12));
            calBigView.setText("--%");
            rawBigView.setText(intentLevel + "%");
            socDetailView.setText("当前显示预置基准模型参数（激活后即可实时生效）");
        }

        String statusStr;
        if (status == BatteryManager.BATTERY_STATUS_CHARGING) statusStr = "充电中";
        else if (status == BatteryManager.BATTERY_STATUS_DISCHARGING) statusStr = "放电中";
        else if (status == BatteryManager.BATTERY_STATUS_FULL) statusStr = "已充满";
        else if (status == BatteryManager.BATTERY_STATUS_NOT_CHARGING) statusStr = "未充电";
        else statusStr = "未知";

        double dualMa = cur1xMa * 2.0;
        double dualW = (dualMa * (voltMv / 1000.0)) / 1000.0;
        telemetryView.setText(String.format(Locale.US,
                "充电状态：%s  |  电池温度：%.1f ℃\n"
                        + "端电压 V_now：%d mV  |  开路电压 V_ocv：%s\n"
                        + "单路电流：%d mA  |  双电芯估算：%d mA (%.2f W)",
                statusStr, tempC,
                voltMv, vocvMv > 0 ? (vocvMv + " mV") : "--",
                cur1xMa, Math.round(dualMa), dualW));

        learningView.setText(String.format(Locale.US,
                "等效双电芯总容量：%.0f mAh（单路 %.0f mAh）\n"
                        + "学习内阻 R0：低温 %.1f mΩ / 常温 %.1f mΩ / 高温 %.1f mΩ\n"
                        + "累计自适应样本：内阻阶跃 %d 次 · 容量更新 %d 次 · 完整周期 %d 轮",
                qEff1x * 2.0, qEff1x,
                r0Cold, r0Mid, r0Warm,
                r0Cnt, qCnt, sessCnt));

        double[] ocv = AdaptiveGaugeModel.DEFAULT_OCV_TABLE;
        if (ocvCsv != null && !ocvCsv.isEmpty()) {
            String[] parts = ocvCsv.split(",");
            if (parts.length == AdaptiveGaugeModel.OCV_BINS) {
                ocv = new double[AdaptiveGaugeModel.OCV_BINS];
                for (int i = 0; i < ocv.length; i++) {
                    try {
                        ocv[i] = Double.parseDouble(parts[i]);
                    } catch (Throwable ignored) {
                        ocv[i] = AdaptiveGaugeModel.DEFAULT_OCV_TABLE[i];
                    }
                }
            }
        }
        StringBuilder grid = new StringBuilder();
        for (int i = ocv.length - 1; i >= 0; i -= 2) {
            grid.append(String.format(Locale.US, "%3d%%: %.3fV", i * 5, ocv[i]));
            if (i - 1 >= 0) {
                grid.append(String.format(Locale.US, "    %3d%%: %.3fV", (i - 1) * 5, ocv[i - 1]));
            }
            if (i - 2 >= 0) grid.append('\n');
        }
        ocvGridView.setText(grid.toString());
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = dp(14);
        card.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        card.setBackground(makeCardBg("#181E29", 14));
        return card;
    }

    private TextView makeCardHeader(String text) {
        TextView tv = makeText(text, 14, "#60A5FA", true);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    private TextView makeText(String text, float sp, String hexColor, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(Color.parseColor(hexColor));
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        return tv;
    }

    private GradientDrawable makeCardBg(String hexColor, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(hexColor));
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}

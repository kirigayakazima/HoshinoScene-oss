package com.abg.battery.gauge;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * LSPosed hook for {@code com.android.server.BatteryService} (package {@code android}).
 * Rewrites {@code HealthInfo.batteryLevel} in memory using the adaptive gauge model
 * without touching kernel drivers or hardware protection thresholds.
 */
public final class BatteryHookEntry implements IXposedHookLoadPackage {

    private static final String TAG = "AdaptiveBatteryGauge";
    private static final File STATE_FILE = new File("/data/system/adaptive_battery_gauge.json");
    private static final long SAVE_INTERVAL_MS = 10 * 60_000L;

    private static final Object LOCK = new Object();
    private static AdaptiveGaugeModel sModel;
    private static OnlineGaugeEstimator sEstimator;
    private static ExecutorService sIoExecutor;

    private static volatile int sLastRawLevel = -1;
    private static volatile int sLastCalLevel = -1;
    private static volatile double sLastSoc = -1.0;
    private static volatile int sLastVocvMv = 0;
    private static volatile int sLastCurrentMa = 0;
    private static volatile int sLastStatus = 0;
    private static volatile long sLastPersistedMs = 0L;

    // Cached reflection fields on android.hardware.health.HealthInfo
    private static Field fLevel;
    private static Field fVoltageMv;
    private static Field fCurrentUa;
    private static Field fTempDeciC;
    private static Field fStatus;
    private static boolean sFieldsResolved = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) {
            return;
        }
        try {
            Class<?> healthInfoCls = XposedHelpers.findClass(
                    "android.hardware.health.HealthInfo", lpparam.classLoader);
            Class<?> batteryServiceCls = XposedHelpers.findClass(
                    "com.android.server.BatteryService", lpparam.classLoader);

            XposedHelpers.findAndHookMethod(
                    batteryServiceCls,
                    "update",
                    healthInfoCls,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            onHealthUpdate(param.args[0]);
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    batteryServiceCls,
                    "broadcastBatteryChangedIntent",
                    Context.class,
                    Intent.class,
                    Bundle.class,
                    boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            attachDiagnostics((Intent) param.args[1]);
                        }
                    });

            XposedBridge.log(TAG + ": hooked BatteryService.update & broadcastBatteryChangedIntent");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": hook setup failed: " + t);
        }
    }

    private static void ensureFields(Object info) throws Throwable {
        if (sFieldsResolved || info == null) return;
        Class<?> cls = info.getClass();
        fLevel = cls.getField("batteryLevel");
        fVoltageMv = cls.getField("batteryVoltageMillivolts");
        fCurrentUa = cls.getField("batteryCurrentMicroamps");
        fTempDeciC = cls.getField("batteryTemperatureTenthsCelsius");
        fStatus = cls.getField("batteryStatus");
        sFieldsResolved = true;
    }

    private static void onHealthUpdate(Object info) {
        if (info == null) return;
        try {
            ensureFields(info);
            int rawLevel = fLevel.getInt(info);
            int voltMv = fVoltageMv.getInt(info);
            int curUa = fCurrentUa.getInt(info);
            int tempDeciC = fTempDeciC.getInt(info);
            int status = fStatus.getInt(info);

            if (curUa == 0 || curUa == Integer.MIN_VALUE) {
                curUa = readSysfsCurrentUa();
            }

            if (rawLevel <= 0 || voltMv < 2500 || voltMv > 5500) {
                sLastRawLevel = rawLevel;
                sLastCalLevel = rawLevel;
                return;
            }

            long nowMs = System.currentTimeMillis();
            double voltageV = voltMv / 1000.0;
            double tempC = tempDeciC / 10.0;

            synchronized (LOCK) {
                if (sModel == null) {
                    sModel = AdaptiveGaugeModel.loadFromFile(STATE_FILE);
                    sIoExecutor = Executors.newSingleThreadExecutor();
                }
                double signedMa = (curUa / 1000.0) * sModel.currentSign;
                AdaptiveGaugeModel.Sample sample = new AdaptiveGaugeModel.Sample(
                        nowMs, signedMa, voltageV, tempC, rawLevel, status, 1);

                if (sEstimator == null) {
                    sEstimator = new OnlineGaugeEstimator(sModel, sample, null);
                }

                int prevSess = sModel.sessionsLearned;
                int calLevel = sEstimator.step(sample, true, true);
                fLevel.setInt(info, calLevel);

                sLastRawLevel = rawLevel;
                sLastCalLevel = calLevel;
                sLastSoc = sEstimator.soc;
                sLastVocvMv = (int) Math.round(sEstimator.lastVocv * 1000.0);
                sLastCurrentMa = (int) Math.round(sEstimator.prev.current1xMa);

                boolean statusChanged = (sLastStatus != 0 && sLastStatus != status);
                sLastStatus = status;

                if (sModel.sessionsLearned != prevSess || statusChanged
                        || (nowMs - sLastPersistedMs) >= SAVE_INTERVAL_MS) {
                    sLastPersistedMs = nowMs;
                    final String snapshot = sModel.serializeState();
                    sIoExecutor.execute(() -> AdaptiveGaugeModel.saveToFileAtomic(STATE_FILE, snapshot));
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": onHealthUpdate error: " + t);
        }
    }

    private static void attachDiagnostics(Intent intent) {
        if (intent == null) return;
        try {
            AdaptiveGaugeModel model;
            synchronized (LOCK) {
                model = sModel;
            }
            intent.putExtra("abg_active", true);
            intent.putExtra("abg_raw_level", sLastRawLevel);
            intent.putExtra("abg_cal_level", sLastCalLevel);
            intent.putExtra("abg_soc", sLastSoc);
            intent.putExtra("abg_vocv_mv", sLastVocvMv);
            intent.putExtra("abg_cur_ma", sLastCurrentMa);
            if (model != null) {
                intent.putExtra("abg_q_eff_mah", model.qEffMah);
                intent.putExtra("abg_r0_cold_mohm", model.r0Cold * 1000.0);
                intent.putExtra("abg_r0_mid_mohm", model.r0Mid * 1000.0);
                intent.putExtra("abg_r0_warm_mohm", model.r0Warm * 1000.0);
                intent.putExtra("abg_r0_updates", model.r0Updates);
                intent.putExtra("abg_q_updates", model.qUpdates);
                intent.putExtra("abg_sessions", model.sessionsLearned);
                intent.putExtra("abg_ocv_csv", model.serializeOcvCsv());
            }
        } catch (Throwable ignored) {
        }
    }

    private static int readSysfsCurrentUa() {
        File f = new File("/sys/class/power_supply/battery/current_now");
        if (!f.canRead()) return 0;
        try (FileInputStream fis = new FileInputStream(f);
             BufferedReader br = new BufferedReader(new InputStreamReader(fis, StandardCharsets.UTF_8))) {
            String line = br.readLine();
            if (line != null) {
                return Integer.parseInt(line.trim());
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }
}

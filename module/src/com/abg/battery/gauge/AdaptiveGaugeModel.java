package com.abg.battery.gauge;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java self-learning battery gauge model pre-seeded from Redmi Note 12 Turbo
 * (marble / PLK110) 10,000 mAh parallel dual-cell historical logs.
 *
 * <p>Uses zero {@code org.json} or Android-only dependencies so unit tests execute
 * identically on desktop JVM and inside Android {@code system_server}.
 */
public final class AdaptiveGaugeModel {

    public static final int OCV_BINS = 21; // 0% .. 100% in 5% steps

    public static final double[] DEFAULT_OCV_TABLE = new double[] {
        3.4000, 3.5600, 3.6400, 3.6950, 3.7350,
        3.7680, 3.7920, 3.8134, 3.8291, 3.8711,
        3.8861, 3.9190, 3.9799, 4.0285, 4.0813,
        4.1355, 4.1869, 4.2473, 4.3086, 4.3557,
        4.4202
    };

    public static final class Sample {
        public final long tsMs;
        public final double current1xMa; // negative = discharge, positive = charge
        public final double voltageV;
        public final double tempC;
        public final int kernelCap;
        public final int status; // 2=charging, 3=discharging, 4=not_charging, 5=full
        public final int screenOn;

        public Sample(long tsMs, double current1xMa, double voltageV, double tempC,
                      int kernelCap, int status, int screenOn) {
            this.tsMs = tsMs;
            this.current1xMa = current1xMa;
            this.voltageV = voltageV;
            this.tempC = tempC;
            this.kernelCap = kernelCap;
            this.status = status;
            this.screenOn = screenOn;
        }
    }

    public double qEffMah = 4722.42; // single-branch mAh (dual = ~9445 mAh)
    public double r0Cold = 0.08500;
    public double r0Mid = 0.08595;
    public double r0Warm = 0.05967;
    public final double[] ocvTable = new double[OCV_BINS];
    public final double[] ocvCounts = new double[OCV_BINS];
    public int r0Updates = 220;
    public int qUpdates = 2;
    public int sessionsLearned = 11;
    public int currentSign = -1; // sysfs >0 on discharge -> negate to negative discharge mA

    // Last persisted real-time anchor for fast reboot continuity
    public double lastSoc = -1.0;
    public int lastDisplayPct = -1;
    public long lastSavedTsMs = 0L;

    public AdaptiveGaugeModel() {
        System.arraycopy(DEFAULT_OCV_TABLE, 0, ocvTable, 0, OCV_BINS);
        for (int i = 0; i < OCV_BINS; i++) {
            ocvCounts[i] = 4.0;
        }
    }

    public int tempBucket(double tempC) {
        if (tempC < 22.0) return 0; // cold
        if (tempC <= 34.0) return 1; // mid
        return 2; // warm
    }

    public double getR0(double tempC) {
        int b = tempBucket(tempC);
        if (b == 0) return r0Cold;
        if (b == 1) return r0Mid;
        return r0Warm;
    }

    public double computeOcv(double voltageV, double current1xMa, double tempC) {
        double iA = Math.max(-6.0, Math.min(6.0, current1xMa / 1000.0));
        return voltageV - iA * getR0(tempC);
    }

    public double lookupSoc(double vOcv) {
        if (vOcv <= ocvTable[0]) return 0.0;
        if (vOcv >= ocvTable[OCV_BINS - 1]) return 100.0;
        for (int i = 0; i < OCV_BINS - 1; i++) {
            double v0 = ocvTable[i];
            double v1 = ocvTable[i + 1];
            if (vOcv >= v0 && vOcv <= v1) {
                double frac = (vOcv - v0) / Math.max(1e-6, v1 - v0);
                return (i + frac) * 5.0;
            }
        }
        return 100.0;
    }

    public Double updateR0Step(Sample prev, Sample curr) {
        double dtS = (curr.tsMs - prev.tsMs) / 1000.0;
        if (dtS <= 0.2 || dtS > 12.0) return null;
        double diMa = curr.current1xMa - prev.current1xMa;
        if (Math.abs(diMa) < 220.0 || Math.abs(curr.voltageV - prev.voltageV) < 0.003) {
            return null;
        }
        if ((Math.abs(curr.voltageV - 3.85) < 1e-4 && Math.abs(curr.current1xMa) > 1500.0)
                || (Math.abs(prev.voltageV - 3.85) < 1e-4 && Math.abs(prev.current1xMa) > 1500.0)) {
            return null;
        }
        double rEst = (curr.voltageV - prev.voltageV) / (diMa / 1000.0);
        if (rEst < 0.015 || rEst > 0.220 || Double.isNaN(rEst)) {
            return null;
        }
        int bucket = tempBucket((prev.tempC + curr.tempC) * 0.5);
        double alpha = 0.04;
        if (bucket == 0) {
            r0Cold = (1.0 - alpha) * r0Cold + alpha * rEst;
        } else if (bucket == 1) {
            r0Mid = (1.0 - alpha) * r0Mid + alpha * rEst;
        } else {
            r0Warm = (1.0 - alpha) * r0Warm + alpha * rEst;
        }
        r0Updates++;
        return rEst;
    }

    public boolean learnFromDischargeSession(List<Sample> samples, Double startSocHint) {
        if (samples == null || samples.size() < 20) return false;
        int n = samples.size();
        double[] cumMah = new double[n];
        cumMah[0] = 0.0;
        for (int i = 1; i < n; i++) {
            Sample p = samples.get(i - 1);
            Sample c = samples.get(i);
            double dtH = Math.max(0.0, (c.tsMs - p.tsMs) / 3600000.0);
            double iEff = OnlineGaugeEstimator.effectiveStepCurrentMa(p, c, dtH);
            cumMah[i] = cumMah[i - 1] + (-iEff) * dtH;
        }
        double totalMah = cumMah[n - 1];
        if (totalMah < 400.0) return false;

        int headLim = Math.min(n, Math.max(15, n / 8));
        int tailStart = Math.max(0, n - Math.max(15, n / 8));
        int firstRestIdx = -1;
        double firstRestVocv = 0.0;
        for (int i = 0; i < headLim; i++) {
            Sample s = samples.get(i);
            if (Math.abs(s.current1xMa) <= 120.0 && s.voltageV >= 3.3) {
                firstRestIdx = i;
                firstRestVocv = computeOcv(s.voltageV, s.current1xMa, s.tempC);
                break;
            }
        }
        int lastRestIdx = -1;
        double lastRestVocv = 0.0;
        for (int i = tailStart; i < n; i++) {
            Sample s = samples.get(i);
            if (Math.abs(s.current1xMa) <= 120.0 && s.voltageV >= 3.3) {
                lastRestIdx = i;
                lastRestVocv = computeOcv(s.voltageV, s.current1xMa, s.tempC);
            }
        }

        Sample s0 = samples.get(0);
        double s0Vocv = computeOcv(s0.voltageV, s0.current1xMa, s0.tempC);
        double socStart;
        int anchorIdx;
        if (startSocHint != null) {
            socStart = startSocHint;
            anchorIdx = 0;
        } else if (s0.kernelCap == 100 && s0Vocv >= 4.36) {
            socStart = 100.0;
            anchorIdx = 0;
        } else if (firstRestIdx >= 0) {
            anchorIdx = firstRestIdx;
            socStart = lookupSoc(firstRestVocv);
        } else {
            anchorIdx = 0;
            socStart = lookupSoc(s0Vocv);
        }

        if (totalMah >= 1000.0 && lastRestIdx > anchorIdx) {
            double spanMah = cumMah[lastRestIdx] - cumMah[anchorIdx];
            double socEndOcv = lookupSoc(lastRestVocv);
            double dSoc = socStart - socEndOcv;
            if (spanMah >= 900.0 && dSoc >= 18.0 && lastRestVocv <= 4.18) {
                double qObs = spanMah / (dSoc / 100.0);
                if (qObs >= 4200.0 && qObs <= 5400.0) {
                    double alphaQ = (socStart >= 98.0) ? 0.25 : 0.15;
                    qEffMah = (1.0 - alphaQ) * qEffMah + alphaQ * qObs;
                    qUpdates++;
                }
            }
        }

        double[] sumV = new double[OCV_BINS];
        double[] sumW = new double[OCV_BINS];
        for (int i = 0; i < n; i++) {
            Sample s = samples.get(i);
            if (Math.abs(s.current1xMa) > 90.0 || s.voltageV < 3.3) continue;
            double trueSoc = socStart - ((cumMah[i] - cumMah[anchorIdx]) / qEffMah) * 100.0;
            if (trueSoc < 0.0 || trueSoc > 100.0) continue;
            double vOcv = computeOcv(s.voltageV, s.current1xMa, s.tempC);
            double pos = trueSoc / 5.0;
            int lo = (int) Math.floor(pos);
            int hi = Math.min(OCV_BINS - 1, lo + 1);
            double frac = pos - lo;
            if (lo >= 0 && lo < OCV_BINS && (1.0 - frac) >= 0.25) {
                double w = 1.0 - frac;
                sumV[lo] += vOcv * w;
                sumW[lo] += w;
            }
            if (hi >= 0 && hi < OCV_BINS && frac >= 0.25 && hi != lo) {
                sumV[hi] += vOcv * frac;
                sumW[hi] += frac;
            }
        }

        for (int b = 0; b < OCV_BINS; b++) {
            if (sumW[b] <= 0.0) continue;
            double vMean = sumV[b] / sumW[b];
            if (b == OCV_BINS - 1 && vMean < 4.36) continue;
            double sessW = Math.min(2.0, Math.sqrt(sumW[b]) * 0.15);
            double prevW = ocvCounts[b];
            double newV = (ocvTable[b] * prevW + vMean * sessW) / (prevW + sessW);
            double delta = Math.max(-0.025, Math.min(0.025, newV - ocvTable[b]));
            ocvTable[b] += delta;
            ocvCounts[b] = Math.min(40.0, prevW + sessW);
        }

        enforceMonotonicOcv();
        sessionsLearned++;
        return true;
    }

    public void enforceMonotonicOcv() {
        double minStep = 0.008;
        ocvTable[0] = Math.max(3.30, Math.min(3.55, ocvTable[0]));
        for (int i = 1; i < OCV_BINS; i++) {
            if (ocvTable[i] < ocvTable[i - 1] + minStep) {
                ocvTable[i] = ocvTable[i - 1] + minStep;
            }
        }
        ocvTable[OCV_BINS - 1] = Math.max(4.36, Math.min(4.48, ocvTable[OCV_BINS - 1]));
    }

    public String serializeOcvCsv() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < OCV_BINS; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.4f", ocvTable[i]));
        }
        return sb.toString();
    }

    public String serializeState() {
        StringBuilder sb = new StringBuilder();
        sb.append("version=1\n");
        sb.append(String.format(Locale.US, "q_eff_mah=%.4f\n", qEffMah));
        sb.append(String.format(Locale.US, "r0_cold=%.6f\n", r0Cold));
        sb.append(String.format(Locale.US, "r0_mid=%.6f\n", r0Mid));
        sb.append(String.format(Locale.US, "r0_warm=%.6f\n", r0Warm));
        sb.append("r0_updates=").append(r0Updates).append('\n');
        sb.append("q_updates=").append(qUpdates).append('\n');
        sb.append("sessions_learned=").append(sessionsLearned).append('\n');
        sb.append("current_sign=").append(currentSign).append('\n');
        sb.append(String.format(Locale.US, "last_soc=%.4f\n", lastSoc));
        sb.append("last_display_pct=").append(lastDisplayPct).append('\n');
        sb.append("last_saved_ts_ms=").append(lastSavedTsMs).append('\n');
        sb.append("ocv_table=").append(serializeOcvCsv()).append('\n');
        sb.append("ocv_counts=");
        for (int i = 0; i < OCV_BINS; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.3f", ocvCounts[i]));
        }
        sb.append('\n');
        return sb.toString();
    }

    public void deserializeState(String text) {
        if (text == null || text.isEmpty()) return;
        Map<String, String> kv = new HashMap<>();
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                kv.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        try {
            if (kv.containsKey("q_eff_mah")) {
                double q = Double.parseDouble(kv.get("q_eff_mah"));
                if (q >= 3500.0 && q <= 6500.0) qEffMah = q;
            }
            if (kv.containsKey("r0_cold")) r0Cold = clampR0(Double.parseDouble(kv.get("r0_cold")), r0Cold);
            if (kv.containsKey("r0_mid")) r0Mid = clampR0(Double.parseDouble(kv.get("r0_mid")), r0Mid);
            if (kv.containsKey("r0_warm")) r0Warm = clampR0(Double.parseDouble(kv.get("r0_warm")), r0Warm);
            if (kv.containsKey("r0_updates")) r0Updates = Integer.parseInt(kv.get("r0_updates"));
            if (kv.containsKey("q_updates")) qUpdates = Integer.parseInt(kv.get("q_updates"));
            if (kv.containsKey("sessions_learned")) sessionsLearned = Integer.parseInt(kv.get("sessions_learned"));
            if (kv.containsKey("current_sign")) {
                int sg = Integer.parseInt(kv.get("current_sign"));
                if (sg == 1 || sg == -1) currentSign = sg;
            }
            if (kv.containsKey("last_soc")) lastSoc = Double.parseDouble(kv.get("last_soc"));
            if (kv.containsKey("last_display_pct")) lastDisplayPct = Integer.parseInt(kv.get("last_display_pct"));
            if (kv.containsKey("last_saved_ts_ms")) lastSavedTsMs = Long.parseLong(kv.get("last_saved_ts_ms"));
            if (kv.containsKey("ocv_table")) {
                String[] parts = kv.get("ocv_table").split(",");
                if (parts.length == OCV_BINS) {
                    for (int i = 0; i < OCV_BINS; i++) {
                        ocvTable[i] = Double.parseDouble(parts[i]);
                    }
                    enforceMonotonicOcv();
                }
            }
            if (kv.containsKey("ocv_counts")) {
                String[] parts = kv.get("ocv_counts").split(",");
                if (parts.length == OCV_BINS) {
                    for (int i = 0; i < OCV_BINS; i++) {
                        ocvCounts[i] = Math.max(1.0, Math.min(40.0, Double.parseDouble(parts[i])));
                    }
                }
            }
        } catch (Throwable ignored) {
            // Keep validated defaults if persisted file is malformed
        }
    }

    private static double clampR0(double val, double fallback) {
        return (val >= 0.015 && val <= 0.220) ? val : fallback;
    }

    public static AdaptiveGaugeModel loadFromFile(File file) {
        AdaptiveGaugeModel m = new AdaptiveGaugeModel();
        if (file == null || !file.isFile()) return m;
        try (FileInputStream fis = new FileInputStream(file);
             InputStreamReader isr = new InputStreamReader(fis, StandardCharsets.UTF_8);
             BufferedReader br = new BufferedReader(isr)) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            m.deserializeState(sb.toString());
        } catch (Throwable ignored) {
        }
        return m;
    }

    public static void saveToFileAtomic(File file, String serialized) {
        if (file == null || serialized == null) return;
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(serialized.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        } catch (Throwable ignored) {
            return;
        }
        tmp.renameTo(file);
    }
}

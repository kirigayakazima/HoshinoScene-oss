package com.abg.battery.gauge;

import com.abg.battery.gauge.AdaptiveGaugeModel.Sample;
import java.util.ArrayList;
import java.util.List;

/**
 * Continuous-time adaptive complementary SOC estimator with anti-rebound latch,
 * automatic current polarity check, and low-battery shutdown safety convergence.
 */
public final class OnlineGaugeEstimator {

    private static final int MAX_CYCLE_SAMPLES = 400;
    private static final long MIN_REST_RECORD_INTERVAL_MS = 60_000L;

    public final AdaptiveGaugeModel model;
    public Sample prev;
    public double soc;
    public int displayPct;
    public double cvFullAccumS = 0.0;
    public double lastVocv = 3.85;
    public int signMismatchStreak = 0;

    private final List<Sample> dischargeHistory = new ArrayList<>();
    private double dischargeStartSoc = -1.0;
    private long lastHistoryTsMs = 0L;

    public OnlineGaugeEstimator(AdaptiveGaugeModel model, Sample initialSample, Double initSocHint) {
        this.model = model;
        this.prev = initialSample;
        double vOcv = model.computeOcv(initialSample.voltageV, initialSample.current1xMa, initialSample.tempC);
        this.lastVocv = vOcv;

        if (initSocHint != null) {
            this.soc = clampSoc(initSocHint);
        } else if (model.lastSoc >= 0.0 && model.lastSavedTsMs > 0L
                && Math.abs(initialSample.tsMs - model.lastSavedTsMs) <= 15 * 60_000L) {
            this.soc = clampSoc(model.lastSoc);
        } else if (initialSample.kernelCap == 100 && vOcv >= 4.36) {
            this.soc = 100.0;
        } else {
            this.soc = model.lookupSoc(vOcv);
        }
        this.displayPct = clampDisplay(this.soc, initialSample.kernelCap);
        if (!isCharging(initialSample.status)) {
            startDischargeCycle(initialSample, this.soc);
        }
    }

    public static boolean isCharging(int status) {
        return status == 2 || status == 5;
    }

    public static double effectiveStepCurrentMa(Sample prev, Sample curr, double dtH) {
        if (dtH <= 0.0) return 0.0;
        double i0 = prev.current1xMa;
        double i1 = curr.current1xMa;

        if (!isCharging(prev.status) && !isCharging(curr.status) && dtH > (10.0 / 60.0)) {
            if (prev.screenOn == 1 && curr.screenOn == 1 && dtH <= 2.0) {
                if (Math.abs(i0) < 5.0 && Math.abs(i1) >= 5.0) return i1;
                if (Math.abs(i1) < 5.0 && Math.abs(i0) >= 5.0) return i0;
                return 0.5 * (i0 + i1);
            }
            boolean has0 = i0 < -2.0;
            boolean has1 = i1 < -2.0;
            if (!has0 && !has1) return -15.0;
            double mag = has0 && has1 ? Math.min(Math.abs(i0), Math.abs(i1))
                    : (has0 ? Math.abs(i0) : Math.abs(i1));
            return -Math.min(mag, 45.0);
        }

        if (Math.abs(i0) < 2.0 && Math.abs(i1) >= 5.0) return i1;
        if (Math.abs(i1) < 2.0 && Math.abs(i0) >= 5.0) return i0;
        return 0.5 * (i0 + i1);
    }

    public int step(Sample curr, boolean learnR0, boolean allowPolarityAutoFix) {
        // Guard against impossible clock jumps backwards
        double dtS = Math.max(0.0, Math.min(6 * 3600.0, (curr.tsMs - prev.tsMs) / 1000.0));
        double dtH = dtS / 3600.0;

        // Auto-verify polarity: while status==3 (discharging) and current > +150mA for 10 ticks, flip sign
        if (allowPolarityAutoFix && curr.status == 3 && curr.current1xMa > 150.0) {
            signMismatchStreak++;
            if (signMismatchStreak >= 10) {
                model.currentSign = -model.currentSign;
                curr = new Sample(curr.tsMs, -curr.current1xMa, curr.voltageV, curr.tempC,
                        curr.kernelCap, curr.status, curr.screenOn);
                signMismatchStreak = 0;
            }
        } else if (curr.status == 3 && curr.current1xMa < -50.0) {
            signMismatchStreak = 0;
        }

        if (learnR0) {
            model.updateR0Step(prev, curr);
        }

        boolean prevChg = isCharging(prev.status);
        boolean currChg = isCharging(curr.status);

        // Transition: discharge -> charge: learn retrospectively from completed discharge cycle
        if (!prevChg && currChg && !dischargeHistory.isEmpty()) {
            double hint = dischargeStartSoc >= 0.0 ? dischargeStartSoc : soc;
            model.learnFromDischargeSession(dischargeHistory, hint);
            dischargeHistory.clear();
            dischargeStartSoc = -1.0;
        } else if (prevChg && !currChg) {
            startDischargeCycle(curr, soc);
        } else if (!currChg) {
            recordDischargeSample(curr);
        }

        double iEff = effectiveStepCurrentMa(prev, curr, dtH);
        double socPred = soc + (iEff * dtH / model.qEffMah) * 100.0;

        double vOcv = model.computeOcv(curr.voltageV, curr.current1xMa, curr.tempC);
        lastVocv = vOcv;
        double socOcv = model.lookupSoc(vOcv);
        double absI = Math.abs(curr.current1xMa);

        double socNew;
        if (!currChg) {
            if (absI <= 60.0 && curr.voltageV >= 3.3) {
                double err = socOcv - socPred;
                if (Math.abs(err) > 3.0) {
                    double k = Math.min(0.05, 1.0 - Math.exp(-dtH / 240.0));
                    double target = socPred + Math.copySign(Math.abs(err) - 3.0, err);
                    socNew = (1.0 - k) * socPred + k * target;
                } else {
                    socNew = socPred;
                }
            } else if (absI <= 180.0 && curr.voltageV >= 3.3) {
                double err = socOcv - socPred;
                if (Math.abs(err) > 4.0) {
                    double k = Math.min(0.03, 1.0 - Math.exp(-dtH / 360.0));
                    double target = socPred + Math.copySign(Math.abs(err) - 4.0, err);
                    socNew = (1.0 - k) * socPred + k * target;
                } else {
                    socNew = socPred;
                }
            } else {
                socNew = socPred;
            }

            // Low-battery shutdown safety convergence
            if (curr.kernelCap <= 10 || curr.voltageV <= 3.55) {
                double tauS = curr.kernelCap <= 5 ? 30.0 : 120.0;
                double w = Math.min(0.25, 1.0 - Math.exp(-Math.max(1.0, dtS) / tauS));
                double safeTarget = Math.min(socNew, (double) curr.kernelCap);
                socNew = (1.0 - w) * socNew + w * safeTarget;
            }
        } else {
            if (absI <= 150.0 && curr.voltageV >= 3.3) {
                double k = Math.min(0.08, 1.0 - Math.exp(-dtH / 24.0));
                socNew = (1.0 - k) * socPred + k * socOcv;
            } else {
                socNew = socPred;
            }
            if (curr.status == 5 || (curr.voltageV >= 4.45 && curr.current1xMa >= 0.0 && curr.current1xMa <= 350.0)) {
                cvFullAccumS += dtS;
                if (cvFullAccumS >= 180.0 || curr.status == 5) {
                    socNew = Math.max(socNew, 99.6);
                }
            } else {
                cvFullAccumS = 0.0;
            }
        }

        soc = clampSoc(socNew);
        int candidatePct = clampDisplay(soc, curr.kernelCap);

        if (!currChg) {
            displayPct = Math.min(displayPct, candidatePct);
            if (curr.kernelCap <= 2) {
                displayPct = Math.min(displayPct, Math.max(0, curr.kernelCap));
            }
        } else {
            if (curr.current1xMa >= -100.0) {
                displayPct = Math.max(displayPct, candidatePct);
            } else {
                displayPct = candidatePct;
            }
        }

        if (curr.kernelCap <= 0) {
            displayPct = 0;
        }

        model.lastSoc = soc;
        model.lastDisplayPct = displayPct;
        model.lastSavedTsMs = curr.tsMs;
        prev = curr;
        return displayPct;
    }

    private void startDischargeCycle(Sample s, double startSoc) {
        dischargeHistory.clear();
        dischargeStartSoc = startSoc;
        dischargeHistory.add(s);
        lastHistoryTsMs = s.tsMs;
    }

    private void recordDischargeSample(Sample s) {
        if (s.tsMs - lastHistoryTsMs >= MIN_REST_RECORD_INTERVAL_MS
                || (Math.abs(s.current1xMa) <= 100.0 && s.tsMs - lastHistoryTsMs >= 30_000L)) {
            if (dischargeHistory.size() >= MAX_CYCLE_SAMPLES) {
                // Keep sparse history by dropping every odd interior sample
                for (int i = dischargeHistory.size() - 2; i >= 1; i -= 2) {
                    dischargeHistory.remove(i);
                }
            }
            dischargeHistory.add(s);
            lastHistoryTsMs = s.tsMs;
        }
    }

    private static double clampSoc(double v) {
        return Math.max(0.0, Math.min(100.0, v));
    }

    private static int clampDisplay(double s, int kernelCap) {
        if (kernelCap <= 0) return 0;
        return Math.max(1, Math.min(100, (int) Math.round(s)));
    }
}

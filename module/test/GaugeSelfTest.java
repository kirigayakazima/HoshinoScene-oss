import com.abg.battery.gauge.AdaptiveGaugeModel;
import com.abg.battery.gauge.AdaptiveGaugeModel.Sample;
import com.abg.battery.gauge.OnlineGaugeEstimator;

import java.util.ArrayList;
import java.util.List;

/** Standalone JVM verification for AdaptiveGaugeModel & OnlineGaugeEstimator. */
public final class GaugeSelfTest {
    public static void main(String[] args) {
        AdaptiveGaugeModel model = new AdaptiveGaugeModel();

        // 1. OCV monotonicity & lookup bounds
        assertTrue(model.lookupSoc(3.30) == 0.0, "lookup low bound");
        assertTrue(model.lookupSoc(4.50) == 100.0, "lookup high bound");
        double s50 = model.lookupSoc(model.ocvTable[10]);
        assertTrue(Math.abs(s50 - 50.0) < 0.01, "lookup 50% exact: " + s50);

        // 2. Serialization round-trip
        model.lastSoc = 73.45;
        model.lastDisplayPct = 73;
        model.lastSavedTsMs = 1796569999000L;
        String serialized = model.serializeState();
        AdaptiveGaugeModel restored = new AdaptiveGaugeModel();
        restored.deserializeState(serialized);
        assertTrue(Math.abs(restored.qEffMah - model.qEffMah) < 0.01, "qEff roundtrip");
        assertTrue(Math.abs(restored.ocvTable[10] - model.ocvTable[10]) < 0.0002, "ocv roundtrip");
        assertTrue(Math.abs(restored.lastSoc - 73.45) < 0.01, "lastSoc roundtrip");

        // 3. R0 learning step
        Sample p0 = new Sample(1000L, -100.0, 4.000, 28.0, 70, 3, 1);
        Sample p1 = new Sample(4000L, -1100.0, 3.920, 28.0, 70, 3, 1);
        Double rEst = model.updateR0Step(p0, p1);
        assertTrue(rEst != null && Math.abs(rEst - 0.080) < 0.001, "rEst ~ 0.080: " + rEst);

        // 4. Anti-rebound & low-battery 0% passthrough
        AdaptiveGaugeModel m2 = new AdaptiveGaugeModel();
        long t = 1_000_000L;
        Sample init = new Sample(t, -50.0, m2.ocvTable[14], 28.0, 60, 3, 1); // ~70%
        OnlineGaugeEstimator est = new OnlineGaugeEstimator(m2, init, 70.0);
        int prevPct = est.displayPct;
        for (int i = 1; i <= 100; i++) {
            t += 180_000L; // 3 min steps (~5h total at -500mA 1x = 2500mAh ~53% drop)
            Sample sc = new Sample(t, -500.0, 3.95 - i * 0.004, 30.0, Math.max(1, 60 - i / 2), 3, 1);
            int pct = est.step(sc, false, true);
            assertTrue(pct <= prevPct, "Anti-rebound violated: " + prevPct + " -> " + pct);
            prevPct = pct;
        }
        // Kernel level == 0 must immediately report 0
        int zeroPct = est.step(new Sample(t + 3000L, -300.0, 3.40, 30.0, 0, 3, 1), false, true);
        assertTrue(zeroPct == 0, "Zero kernel level must passthrough 0, got " + zeroPct);

        // 5. Discharge -> charge transition triggers retrospective session learning
        AdaptiveGaugeModel m3 = new AdaptiveGaugeModel();
        List<Sample> cycle = new ArrayList<>();
        long ct = 2_000_000L;
        for (int i = 0; i <= 30; i++) {
            double v = 4.30 - i * 0.014; // 4.30 -> 3.88
            cycle.add(new Sample(ct + i * 600_000L, -250.0, v, 28.0, 90 - i, 3, 0));
        }
        boolean learned = m3.learnFromDischargeSession(cycle, 90.0);
        assertTrue(learned && m3.sessionsLearned == 12, "Session learning triggered");

        System.out.println("GaugeSelfTest: ALL PASSED (qEff=" + m3.qEffMah + ", sessions=" + m3.sessionsLearned + ")");
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("ASSERT FAILED: " + msg);
        }
    }
}

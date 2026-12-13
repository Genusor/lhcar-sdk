package io.lhcar.fpv;

import android.os.SystemClock;
import android.util.Log;
import org.json.JSONObject;
import java.util.Locale;
import mobile.Session;

/** Owned exclusively by the video executor. Rates use monotonic elapsed time. */
final class Telemetry {
    private Session session;
    private long time, frames, bytes, packets, dropped, presented;
    private long decodeCount, decodeFailures, decodeNanos, decodeMax;
    void decoded(long nanos, boolean ok) { decodeCount++; if (!ok) decodeFailures++; decodeNanos += nanos; decodeMax = Math.max(decodeMax,nanos); }
    String sample(Session current, JSONObject j, long shown, boolean lowLatency) {
        long now = SystemClock.elapsedRealtime();
        long f = j.optLong("Frames"), b = j.optLong("Bytes");
        long p = j.optLong("Packets"), d = j.optLong("Dropped");
        if (session != current || f < frames || b < bytes || p < packets || d < dropped) {
            session = current; presented=shown; time = now; frames = f; bytes = b; packets = p; dropped = d;
            decodeCount=decodeFailures=decodeNanos=decodeMax=0;
            return "Telemetry: collecting...";
        }
        if (now - time < 1000) return null;
        double seconds = (now - time) / 1000.0;
        long df = f - frames, dd = d - dropped;
        double loss = df + dd == 0 ? 0 : 100.0 * dd / (df + dd);
        String age = j.optLong("FrameAgeMs", -1) < 0 ? "n/a" : j.optLong("FrameAgeMs") + " ms";
        String state = j.optBoolean("Armed") ? (j.optBoolean("VideoBlocked") ? "BLOCKED" : "ARMED") : "SAFE";
        String result = String.format(Locale.US,
            "%.1f FPS | %.2f Mbps | %.0f pkt/s\nLoss: %.1f%% (%d total) | %s\nAge: %s | Max gap: %d ms\nDup: %d | Late: %d",
            df / seconds, (b - bytes) * 8.0 / seconds / 1e6, (p - packets) / seconds,
            loss, d, state, age, j.optLong("MaxFrameGapMs"), j.optLong("Duplicates"), j.optLong("Late"));
        try { j.put("DecodeAttempts",decodeCount); j.put("DecodeFailures",decodeFailures); j.put("DecodeMeanMs",decodeCount==0?0:decodeNanos/1e6/decodeCount); j.put("DecodeMaxMs",decodeMax/1e6); } catch (org.json.JSONException ignored) {}
        try { j.put("DecodedFPS",(decodeCount-decodeFailures)/seconds); j.put("PresentedFPS",(shown-presented)/seconds); j.put("LowLatencyRequested",lowLatency); } catch(org.json.JSONException ignored) {}
        result += String.format(Locale.US,"\nDecoded: %.1f | UI: %.1f | LL: %s",(decodeCount-decodeFailures)/seconds,(shown-presented)/seconds,lowLatency?"ON":"OFF");
        presented=shown;
        decodeCount=decodeFailures=decodeNanos=decodeMax=0;
        Log.i("LHCarTelemetry", result.replace('\n', ' ') + " | " + j.toString());
        time = now; frames = f; bytes = b; packets = p; dropped = d;
        return result;
    }
}

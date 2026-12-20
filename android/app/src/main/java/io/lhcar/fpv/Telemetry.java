package io.lhcar.fpv;

import android.os.SystemClock;
import android.util.Log;
import org.json.JSONObject;
import java.util.Locale;
import mobile.Session;

/** Owned exclusively by the video executor. Rates use monotonic elapsed time. */
final class Telemetry {
    private Session session;
    private final java.util.ArrayDeque<String> history=new java.util.ArrayDeque<>();
    private volatile String compact="…";
    private volatile String fps="— FPS";
    private volatile int qualityColor=0xffffffff;
    private long baseDropped, baseFrames;
    private long displayMaxGap;
    String compact(){return compact;}
    String fps(){return fps;}
    int qualityColor(){return qualityColor;}
    void reset(){session=null;}
    synchronized String export(){return "LHCar v0.5.5 telemetry (last 600 samples)\n"+android.text.TextUtils.join("\n",history);}
    private synchronized void record(String line){if(history.size()>=600)history.removeFirst();history.addLast(line);}
    private long time, frames, bytes, packets, dropped, presented;
    private long decodeCount, decodeFailures, decodeNanos, decodeMax;
    void decoded(long nanos, boolean ok) { decodeCount++; if (!ok) decodeFailures++; decodeNanos += nanos; decodeMax = Math.max(decodeMax,nanos); }
    String sample(Session current, JSONObject j, long shown, boolean lowLatency) {
        long now = SystemClock.elapsedRealtime();
        long f = j.optLong("Frames"), b = j.optLong("Bytes");
        long p = j.optLong("Packets"), d = j.optLong("Dropped");
        if (session != current || f < frames || b < bytes || p < packets || d < dropped) {
            session = current; baseDropped=d;baseFrames=f;displayMaxGap=0;compact="…";fps="— FPS";qualityColor=0xffffffff; presented=shown; time = now; frames = f; bytes = b; packets = p; dropped = d;
            decodeCount=decodeFailures=decodeNanos=decodeMax=0;
            return "Telemetry: collecting...";
        }
        if (now - time < 1000) return null;
        double seconds = (now - time) / 1000.0;
        long df = f - frames, dd = d - dropped;
        double loss = df + dd == 0 ? 0 : 100.0 * dd / (df + dd);
        double totalLoss=f-baseFrames+d-baseDropped==0?0:100.0*(d-baseDropped)/(f-baseFrames+d-baseDropped);
        long frameAge=j.optLong("FrameAgeMs",-1);
        qualityColor=frameAge<0||frameAge>500||loss>=10?0xffff7777:loss>=1||df/seconds<18?0xffffd166:0xff9be7a2;
        fps=String.format(Locale.US,"%.0f FPS",df/seconds);
        compact=String.format(Locale.US,"%.1f FPS | Loss %.2f%% | %s",df/seconds,totalLoss,frameAge<0?"—":frameAge+" ms");
        String age = j.optLong("FrameAgeMs", -1) < 0 ? "n/a" : j.optLong("FrameAgeMs") + " ms";
        String state = j.optBoolean("Armed") ? (j.optBoolean("VideoBlocked") ? "BLOCKED" : "ARMED") : "SAFE";
        String result = String.format(Locale.US,
            "%.1f FPS | %.2f Mbps | %.0f pkt/s\nLoss: %.1f%% (%d total) | %s\nAge: %s | Max gap: %d ms\nDup: %d | Late: %d",
            df / seconds, (b - bytes) * 8.0 / seconds / 1e6, (p - packets) / seconds,
            loss, d-baseDropped, state, age, j.optLong("MaxFrameGapMs"), j.optLong("Duplicates"), j.optLong("Late"));
        try { j.put("DecodeAttempts",decodeCount); j.put("DecodeFailures",decodeFailures); j.put("DecodeMeanMs",decodeCount==0?0:decodeNanos/1e6/decodeCount); j.put("DecodeMaxMs",decodeMax/1e6); } catch (org.json.JSONException ignored) {}
        try { j.put("DecodedFPS",(decodeCount-decodeFailures)/seconds); j.put("PresentedFPS",(shown-presented)/seconds); j.put("LowLatencyRequested",lowLatency); } catch(org.json.JSONException ignored) {}
        result += String.format(Locale.US,"\nDecoded: %.1f | UI: %.1f | LL: %s",(decodeCount-decodeFailures)/seconds,(shown-presented)/seconds,lowLatency?"ON":"OFF");
        presented=shown;
        decodeCount=decodeFailures=decodeNanos=decodeMax=0;
        record(new java.util.Date()+" | "+j.toString());
        Log.i("LHCarTelemetry", result.replace('\n', ' ') + " | " + j.toString());
        time = now; frames = f; bytes = b; packets = p; dropped = d;
        return result;
    }
}

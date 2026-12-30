package com.codelphi.airplay;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** The single UPnP AVTransport instance, serialized on the Media3 player looper. */
final class DlnaControl {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private String uri = "", metadata = "", nextUri = "", nextMetadata = "";
    private String session = "";
    private boolean playRequested;
    private float stoppedPosition;
    private int volume = 100;
    private boolean mute;

    static final class Fault extends Exception {
        final int code;
        Fault(int code, String message) { super(message); this.code = code; }
    }

    static <T> T onMain(Callable<T> callable) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) return callable.call();
        FutureTask<T> task = new FutureTask<>(callable);
        MAIN.post(task);
        try { return task.get(4, TimeUnit.SECONDS); }
        catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        } catch (TimeoutException e) {
            task.cancel(false);
            throw new Fault(501, "Action Failed");
        }
    }

    String handle(DlnaXml.Service service, String action, Map<String, String> args) throws Exception {
        return onMain(() -> {
            if (service != DlnaXml.Service.CM && !"0".equals(args.get("InstanceID"))) {
                throw new Fault(718, "Invalid InstanceID");
            }
            if (!action.startsWith("Get")) Log.i("DlnaReceiver", service.name + " " + action);
            switch (service) {
                case AV: return transport(action, args);
                case RC: return rendering(action, args);
                default: return connection(action, args);
            }
        });
    }

    private String transport(String action, Map<String, String> args) throws Fault {
        switch (action) {
            case "SetAVTransportURI": {
                String location = required(args, "CurrentURI");
                if (!location.isEmpty() && !MediaReceiver.validMediaUri(location)) throw new Fault(714, "Illegal MIME-type or URI");
                MediaReceiver.stopDlna(session);
                uri = location;
                metadata = args.getOrDefault("CurrentURIMetaData", "");
                nextUri = nextMetadata = "";
                session = UUID.randomUUID().toString();
                playRequested = false;
                stoppedPosition = 0;
                return "";
            }
            case "SetNextAVTransportURI": {
                String location = required(args, "NextURI");
                if (!location.isEmpty() && !MediaReceiver.validMediaUri(location)) throw new Fault(714, "Illegal MIME-type or URI");
                nextUri = location;
                nextMetadata = args.getOrDefault("NextURIMetaData", "");
                return "";
            }
            case "Play":
                if (!"1".equals(args.getOrDefault("Speed", "1")) && !"1.0".equals(args.get("Speed")))
                    throw new Fault(717, "Play speed not supported");
                play();
                return "";
            case "Pause":
                if (!MediaReceiver.ownsDlna(session)) throw new Fault(701, "Transition not available");
                playRequested = false;
                MediaReceiver.setDlnaPlaying(session, false);
                return "";
            case "Stop":
                playRequested = false;
                stoppedPosition = 0;
                MediaReceiver.stopDlna(session);
                return "";
            case "Seek": {
                String unit = required(args, "Unit");
                if (!"REL_TIME".equals(unit) && !"ABS_TIME".equals(unit)) throw new Fault(710, "Seek mode not supported");
                if (uri.isEmpty()) throw new Fault(701, "Transition not available");
                float position = parseTime(required(args, "Target"));
                double[] state = MediaReceiver.dlnaInfo(session);
                if (state[0] > 0) position = (float) Math.min(position, state[0]);
                stoppedPosition = position;
                MediaReceiver.seekDlna(session, position);
                return "";
            }
            case "Next":
                if (nextUri.isEmpty()) throw new Fault(711, "Illegal seek target");
                MediaReceiver.stopDlna(session);
                uri = nextUri;
                metadata = nextMetadata;
                nextUri = nextMetadata = "";
                session = UUID.randomUUID().toString();
                stoppedPosition = 0;
                play();
                return "";
            case "Previous":
                if (uri.isEmpty()) throw new Fault(701, "Transition not available");
                stoppedPosition = 0;
                MediaReceiver.seekDlna(session, 0);
                return "";
            case "GetTransportInfo":
                return values("CurrentTransportState", transportState(), "CurrentTransportStatus", "OK", "CurrentSpeed", "1");
            case "GetPositionInfo": {
                double[] info = MediaReceiver.dlnaInfo(session);
                String duration = time(info[0]);
                String position = time(info[1] >= 0 ? info[1] : stoppedPosition);
                return values("Track", uri.isEmpty() ? "0" : "1", "TrackDuration", duration,
                        "TrackMetaData", metadata, "TrackURI", uri, "RelTime", position, "AbsTime", position,
                        "RelCount", "-1", "AbsCount", "-1");
            }
            case "GetMediaInfo":
                return values("NrTracks", uri.isEmpty() ? "0" : "1", "MediaDuration", time(MediaReceiver.dlnaInfo(session)[0]),
                        "CurrentURI", uri, "CurrentURIMetaData", metadata, "NextURI", nextUri, "NextURIMetaData", nextMetadata,
                        "PlayMedium", uri.isEmpty() ? "NONE" : "NETWORK", "RecordMedium", "NOT_IMPLEMENTED", "WriteStatus", "NOT_IMPLEMENTED");
            case "GetDeviceCapabilities":
                return values("PlayMedia", "NETWORK", "RecMedia", "NOT_IMPLEMENTED", "RecQualityModes", "NOT_IMPLEMENTED");
            case "GetTransportSettings":
                return values("PlayMode", "NORMAL", "RecQualityMode", "NOT_IMPLEMENTED");
            case "GetCurrentTransportActions":
                return values("Actions", actions());
            case "SetPlayMode":
                if (!"NORMAL".equals(args.get("NewPlayMode"))) throw new Fault(712, "Play mode not supported");
                return "";
            default: throw new Fault(401, "Invalid Action");
        }
    }

    private String actions() {
        if (uri.isEmpty()) return "";
        return MediaReceiver.ownsDlna(session) ? "Play,Pause,Stop,Seek" : "Play,Seek";
    }

    private void play() throws Fault {
        if (uri.isEmpty()) throw new Fault(716, "Resource not found");
        playRequested = true;
        if (MediaReceiver.ownsDlna(session)) MediaReceiver.setDlnaPlaying(session, true);
        else MediaReceiver.prepareDlna(uri, stoppedPosition, session, effectiveVolume(), true);
    }

    private String transportState() {
        if (uri.isEmpty()) return "NO_MEDIA_PRESENT";
        if (!MediaReceiver.ownsDlna(session)) return "STOPPED";
        double[] info = MediaReceiver.dlnaInfo(session);
        if (!playRequested) return "PAUSED_PLAYBACK";
        if (info[2] > 0) return "PLAYING";
        return "TRANSITIONING";
    }

    private String rendering(String action, Map<String, String> args) throws Fault {
        if (args.containsKey("Channel") && !"Master".equals(args.get("Channel")))
            throw new Fault(402, "Invalid Args");
        switch (action) {
            case "GetVolume": return values("CurrentVolume", Integer.toString(volume));
            case "SetVolume": {
                int desired;
                try { desired = Integer.parseInt(required(args, "DesiredVolume")); }
                catch (NumberFormatException e) { throw new Fault(402, "Invalid Args"); }
                if (desired < 0 || desired > 100) throw new Fault(601, "Argument Value Out of Range");
                volume = desired;
                MediaReceiver.setDlnaVolume(effectiveVolume());
                return "";
            }
            case "GetMute": return values("CurrentMute", mute ? "1" : "0");
            case "SetMute": {
                String value = required(args, "DesiredMute");
                if (!"1".equals(value) && !"0".equals(value) && !"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value))
                    throw new Fault(402, "Invalid Args");
                mute = "1".equals(value) || "true".equalsIgnoreCase(value);
                MediaReceiver.setDlnaVolume(effectiveVolume());
                return "";
            }
            case "ListPresets": return values("CurrentPresetNameList", "FactoryDefaults");
            case "SelectPreset":
                if (!"FactoryDefaults".equals(args.get("PresetName"))) throw new Fault(701, "Invalid Name");
                volume = 100;
                mute = false;
                MediaReceiver.setDlnaVolume(effectiveVolume());
                return "";
            default: throw new Fault(401, "Invalid Action");
        }
    }

    private float effectiveVolume() { return mute ? 0 : volume / 100f; }

    private String connection(String action, Map<String, String> args) throws Fault {
        switch (action) {
            case "GetProtocolInfo": return values("Source", "", "Sink", DlnaXml.PROTOCOL_INFO);
            case "GetCurrentConnectionIDs": return values("ConnectionIDs", "0");
            case "GetCurrentConnectionInfo":
                if (!"0".equals(args.get("ConnectionID"))) throw new Fault(706, "Invalid Connection Reference");
                return values("RcsID", "0", "AVTransportID", "0", "ProtocolInfo", "http-get:*:*:*",
                        "PeerConnectionManager", "", "PeerConnectionID", "-1", "Direction", "Input", "Status", "OK");
            default: throw new Fault(401, "Invalid Action");
        }
    }

    String eventState(DlnaXml.Service service) throws Exception {
        return onMain(() -> eventStateOnMain(service));
    }

    private String eventStateOnMain(DlnaXml.Service service) {
        String change;
        if (service == DlnaXml.Service.AV) {
            change = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\"><InstanceID val=\"0\">"
                    + eventValue("TransportState", transportState())
                    + eventValue("TransportStatus", "OK") + eventValue("TransportPlaySpeed", "1")
                    + eventValue("AVTransportURI", uri) + eventValue("CurrentTrackURI", uri)
                    + eventValue("CurrentTrack", uri.isEmpty() ? "0" : "1")
                    + eventValue("CurrentTrackDuration", time(MediaReceiver.dlnaInfo(session)[0]))
                    + eventValue("CurrentTransportActions", actions()) + "</InstanceID></Event>";
        } else if (service == DlnaXml.Service.RC) {
            change = "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\"><InstanceID val=\"0\">"
                    + "<Volume channel=\"Master\" val=\"" + volume + "\"/><Mute channel=\"Master\" val=\"" + (mute ? "1" : "0")
                    + "\"/></InstanceID></Event>";
        } else {
            return property("SourceProtocolInfo", "") + property("SinkProtocolInfo", DlnaXml.PROTOCOL_INFO)
                    + property("CurrentConnectionIDs", "0");
        }
        return property("LastChange", change);
    }

    private static String eventValue(String name, String value) {
        return "<" + name + " val=\"" + DlnaXml.escape(value) + "\"/>";
    }

    private static String property(String name, String value) {
        return "<e:property>" + DlnaXml.tag(name, value) + "</e:property>";
    }

    private static String required(Map<String, String> args, String name) throws Fault {
        String value = args.get(name);
        if (value == null) throw new Fault(402, "Invalid Args");
        return value;
    }

    private static float parseTime(String value) throws Fault {
        try {
            String[] parts = value.split(":");
            if (parts.length != 3) throw new NumberFormatException();
            double hours = Long.parseLong(parts[0]), minutes = Integer.parseInt(parts[1]), seconds = Double.parseDouble(parts[2]);
            double total = hours * 3600 + minutes * 60 + seconds;
            if (!Double.isFinite(total) || hours < 0 || minutes < 0 || minutes >= 60 || seconds < 0 || seconds >= 60
                    || total > 365 * 86400d) throw new NumberFormatException();
            return (float) total;
        } catch (NumberFormatException e) { throw new Fault(711, "Illegal seek target"); }
    }

    private static String time(double seconds) {
        long whole = (long) Math.max(0, seconds);
        return String.format(Locale.ROOT, "%02d:%02d:%02d", whole / 3600, whole / 60 % 60, whole % 60);
    }

    private static String values(String... fields) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < fields.length; i += 2) out.append(DlnaXml.tag(fields[i], fields[i + 1]));
        return out.toString();
    }
}

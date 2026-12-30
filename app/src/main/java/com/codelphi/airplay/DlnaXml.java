package com.codelphi.airplay;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** UPnP device and service descriptions generated from the actions implemented by DlnaControl. */
final class DlnaXml {
    static final String DEVICE = "urn:schemas-upnp-org:device:MediaRenderer:1";
    static final String HEADER = "<?xml version=\"1.0\" encoding=\"utf-8\"?>";
    static final String PROTOCOL_INFO = "http-get:*:video/mp4:*,http-get:*:video/mpeg:*,"
            + "http-get:*:video/x-matroska:*,http-get:*:video/mp2t:*,http-get:*:video/webm:*,"
            + "http-get:*:application/vnd.apple.mpegurl:*,http-get:*:application/x-mpegURL:*,"
            + "http-get:*:audio/mpeg:*,http-get:*:audio/mp4:*,http-get:*:audio/aac:*,http-get:*:*:*";

    enum Service {
        AV("AVTransport", "avtransport"),
        RC("RenderingControl", "renderingcontrol"),
        CM("ConnectionManager", "connectionmanager");

        final String name, path, type, id;
        Service(String name, String path) {
            this.name = name;
            this.path = path;
            this.type = "urn:schemas-upnp-org:service:" + name + ":1";
            this.id = "urn:upnp-org:serviceId:" + name;
        }
        String scpd() { return "/" + path + ".xml"; }
        String control() { return "/control/" + path; }
        String event() { return "/event/" + path; }
    }

    private DlnaXml() {}

    static String escape(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    static String tag(String name, String value) { return "<" + name + ">" + escape(value) + "</" + name + ">"; }

    static String description(String name, String udn) {
        StringBuilder out = new StringBuilder(HEADER).append("<root xmlns=\"urn:schemas-upnp-org:device-1-0\">")
                .append("<specVersion><major>1</major><minor>0</minor></specVersion><device>")
                .append(tag("deviceType", DEVICE)).append(tag("friendlyName", name))
                .append(tag("manufacturer", "HomeCast")).append(tag("modelDescription", "HomeCast media receiver"))
                .append(tag("modelName", "HomeCast")).append(tag("modelNumber", "1.5.0"))
                .append(tag("UDN", udn)).append("<serviceList>");
        for (Service service : Service.values()) {
            out.append("<service>").append(tag("serviceType", service.type)).append(tag("serviceId", service.id))
                    .append(tag("SCPDURL", service.scpd())).append(tag("controlURL", service.control()))
                    .append(tag("eventSubURL", service.event())).append("</service>");
        }
        return out.append("</serviceList></device></root>").toString();
    }

    private static final class Schema {
        final List<String> actions = new ArrayList<>(), variables = new ArrayList<>();

        Schema action(String name, String... args) {
            StringBuilder action = new StringBuilder("<action>").append(tag("name", name));
            if (args.length > 0) {
                action.append("<argumentList>");
                for (String arg : args) {
                    String[] fields = arg.split(":", 3);
                    action.append("<argument>").append(tag("name", fields[0])).append(tag("direction", fields[1]))
                            .append(tag("relatedStateVariable", fields[2])).append("</argument>");
                }
                action.append("</argumentList>");
            }
            actions.add(action.append("</action>").toString());
            return this;
        }

        Schema var(String name, String type, String initial, boolean evented, String... values) {
            StringBuilder var = new StringBuilder("<stateVariable sendEvents=\"").append(evented ? "yes" : "no").append("\">")
                    .append(tag("name", name)).append(tag("dataType", type));
            if (initial != null) var.append(tag("defaultValue", initial));
            if (values.length > 0) {
                var.append("<allowedValueList>");
                for (String value : values) var.append(tag("allowedValue", value));
                var.append("</allowedValueList>");
            }
            if ("Volume".equals(name)) var.append("<allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange>");
            variables.add(var.append("</stateVariable>").toString());
            return this;
        }

        String xml() {
            return HEADER + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion>"
                    + "<actionList>" + String.join("", actions) + "</actionList><serviceStateTable>"
                    + String.join("", variables) + "</serviceStateTable></scpd>";
        }
    }

    private static final String I = "InstanceID:in:A_ARG_TYPE_InstanceID";
    private static final String CH = "Channel:in:A_ARG_TYPE_Channel";

    static String scpd(Service service) {
        switch (service) {
            case AV: return av();
            case RC: return rc();
            default: return cm();
        }
    }

    private static String av() {
        Schema s = new Schema()
                .action("SetAVTransportURI", I, "CurrentURI:in:AVTransportURI", "CurrentURIMetaData:in:AVTransportURIMetaData")
                .action("SetNextAVTransportURI", I, "NextURI:in:NextAVTransportURI", "NextURIMetaData:in:NextAVTransportURIMetaData")
                .action("GetMediaInfo", I, "NrTracks:out:NumberOfTracks", "MediaDuration:out:CurrentMediaDuration",
                        "CurrentURI:out:AVTransportURI", "CurrentURIMetaData:out:AVTransportURIMetaData",
                        "NextURI:out:NextAVTransportURI", "NextURIMetaData:out:NextAVTransportURIMetaData",
                        "PlayMedium:out:PlaybackStorageMedium", "RecordMedium:out:RecordStorageMedium", "WriteStatus:out:RecordMediumWriteStatus")
                .action("GetTransportInfo", I, "CurrentTransportState:out:TransportState",
                        "CurrentTransportStatus:out:TransportStatus", "CurrentSpeed:out:TransportPlaySpeed")
                .action("GetPositionInfo", I, "Track:out:CurrentTrack", "TrackDuration:out:CurrentTrackDuration",
                        "TrackMetaData:out:CurrentTrackMetaData", "TrackURI:out:CurrentTrackURI",
                        "RelTime:out:RelativeTimePosition", "AbsTime:out:AbsoluteTimePosition",
                        "RelCount:out:RelativeCounterPosition", "AbsCount:out:AbsoluteCounterPosition")
                .action("GetDeviceCapabilities", I, "PlayMedia:out:PossiblePlaybackStorageMedia",
                        "RecMedia:out:PossibleRecordStorageMedia", "RecQualityModes:out:PossibleRecordQualityModes")
                .action("GetTransportSettings", I, "PlayMode:out:CurrentPlayMode", "RecQualityMode:out:CurrentRecordQualityMode")
                .action("GetCurrentTransportActions", I, "Actions:out:CurrentTransportActions")
                .action("Play", I, "Speed:in:TransportPlaySpeed")
                .action("Pause", I).action("Stop", I).action("Next", I).action("Previous", I)
                .action("Seek", I, "Unit:in:A_ARG_TYPE_SeekMode", "Target:in:A_ARG_TYPE_SeekTarget")
                .action("SetPlayMode", I, "NewPlayMode:in:CurrentPlayMode")
                .var("A_ARG_TYPE_InstanceID", "ui4", "0", false)
                .var("TransportState", "string", "NO_MEDIA_PRESENT", false, "NO_MEDIA_PRESENT", "STOPPED", "PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK")
                .var("TransportStatus", "string", "OK", false, "OK", "ERROR_OCCURRED")
                .var("TransportPlaySpeed", "string", "1", false, "1")
                .var("NumberOfTracks", "ui4", "0", false).var("CurrentTrack", "ui4", "0", false)
                .var("CurrentPlayMode", "string", "NORMAL", false, "NORMAL")
                .var("CurrentRecordQualityMode", "string", "NOT_IMPLEMENTED", false)
                .var("CurrentTransportActions", "string", "", false)
                .var("A_ARG_TYPE_SeekMode", "string", "REL_TIME", false, "REL_TIME", "ABS_TIME")
                .var("A_ARG_TYPE_SeekTarget", "string", null, false)
                .var("LastChange", "string", "", true);
        for (String name : Arrays.asList("CurrentTrackDuration", "CurrentMediaDuration", "RelativeTimePosition", "AbsoluteTimePosition"))
            s.var(name, "string", "00:00:00", false);
        for (String name : Arrays.asList("RelativeCounterPosition", "AbsoluteCounterPosition"))
            s.var(name, "i4", "-1", false);
        for (String name : Arrays.asList("AVTransportURI", "CurrentTrackURI", "NextAVTransportURI"))
            s.var(name, "uri", "", false);
        for (String name : Arrays.asList("AVTransportURIMetaData", "CurrentTrackMetaData", "NextAVTransportURIMetaData"))
            s.var(name, "string", "", false);
        for (String name : Arrays.asList("PlaybackStorageMedium", "RecordStorageMedium", "RecordMediumWriteStatus",
                "PossiblePlaybackStorageMedia", "PossibleRecordStorageMedia", "PossibleRecordQualityModes"))
            s.var(name, "string", "NOT_IMPLEMENTED", false);
        return s.xml();
    }

    private static String rc() {
        return new Schema()
                .action("ListPresets", I, "CurrentPresetNameList:out:PresetNameList")
                .action("SelectPreset", I, "PresetName:in:A_ARG_TYPE_PresetName")
                .action("GetVolume", I, CH, "CurrentVolume:out:Volume")
                .action("SetVolume", I, CH, "DesiredVolume:in:Volume")
                .action("GetMute", I, CH, "CurrentMute:out:Mute")
                .action("SetMute", I, CH, "DesiredMute:in:Mute")
                .var("A_ARG_TYPE_InstanceID", "ui4", "0", false)
                .var("A_ARG_TYPE_Channel", "string", "Master", false, "Master")
                .var("A_ARG_TYPE_PresetName", "string", "FactoryDefaults", false, "FactoryDefaults")
                .var("PresetNameList", "string", "FactoryDefaults", false)
                .var("Volume", "ui2", "100", false)
                .var("Mute", "boolean", "0", false)
                .var("LastChange", "string", "", true).xml();
    }

    private static String cm() {
        return new Schema()
                .action("GetProtocolInfo", "Source:out:SourceProtocolInfo", "Sink:out:SinkProtocolInfo")
                .action("GetCurrentConnectionIDs", "ConnectionIDs:out:CurrentConnectionIDs")
                .action("GetCurrentConnectionInfo", "ConnectionID:in:A_ARG_TYPE_ConnectionID",
                        "RcsID:out:A_ARG_TYPE_RcsID", "AVTransportID:out:A_ARG_TYPE_AVTransportID",
                        "ProtocolInfo:out:A_ARG_TYPE_ProtocolInfo", "PeerConnectionManager:out:A_ARG_TYPE_ConnectionManager",
                        "PeerConnectionID:out:A_ARG_TYPE_ConnectionID", "Direction:out:A_ARG_TYPE_Direction",
                        "Status:out:A_ARG_TYPE_ConnectionStatus")
                .var("SourceProtocolInfo", "string", "", true).var("SinkProtocolInfo", "string", PROTOCOL_INFO, true)
                .var("CurrentConnectionIDs", "string", "0", true)
                .var("A_ARG_TYPE_ConnectionID", "i4", "0", false).var("A_ARG_TYPE_RcsID", "i4", "0", false)
                .var("A_ARG_TYPE_AVTransportID", "i4", "0", false).var("A_ARG_TYPE_ProtocolInfo", "string", "", false)
                .var("A_ARG_TYPE_ConnectionManager", "string", "", false)
                .var("A_ARG_TYPE_Direction", "string", "Input", false, "Input", "Output")
                .var("A_ARG_TYPE_ConnectionStatus", "string", "OK", false, "OK", "Unknown")
                .xml();
    }
}

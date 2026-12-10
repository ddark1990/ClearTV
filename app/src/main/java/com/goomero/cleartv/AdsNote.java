package com.goomero.cleartv;

/**
 * The short line on Tubi and Pluto TV, the two services at the end of the list whose live picture still
 * contains broadcast ads. Prime Video, YouTube and Paramount+ have no line.
 */
public final class AdsNote {
    private AdsNote() {}

    /** Sentence for a header. Null for Prime Video, YouTube and Paramount+. */
    public static String of(String serviceId) {
        if ("tubi".equals(serviceId) || "pluto".equals(serviceId)) return "Live ads stay";
        return null;
    }

    /** Shorter form for a corner of a tile. */
    public static String pill(String serviceId) {
        if ("tubi".equals(serviceId) || "pluto".equals(serviceId)) return "Live ads";
        return null;
    }
}

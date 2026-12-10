package com.goomero.cleartv.state;

/** How an overlay on the theme screen treats keys. A missing tag is not a mode. */
public enum OverlayMode {
    /** Nothing over the list. */
    NONE,
    /** OK or BACK closes it. */
    DISMISS,
    /** A text field: BACK closes it, other keys go to the field. */
    INPUT
}

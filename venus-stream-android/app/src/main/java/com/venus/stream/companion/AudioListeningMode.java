package com.venus.stream.companion;

enum AudioListeningMode {
    ORIGINAL("original", "原声"),
    SOFT("soft", "柔和"),
    NIGHT("night", "夜听");

    final String id;
    final String label;

    AudioListeningMode(String id, String label) {
        this.id = id;
        this.label = label;
    }

    static AudioListeningMode fromId(String id) {
        for (var mode : values()) {
            if (mode.id.equals(id)) return mode;
        }
        return null;
    }
}

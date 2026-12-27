package com.codelphi.airplay;

enum VideoProfile {
    UHD60("4K 超清 · 60fps", 3840, 2160, 60),
    UHD("4K 超清 · 30fps", 3840, 2160, 30),
    QHD60("2K 高清 · 60fps", 2560, 1440, 60),
    QHD("2K 高清 · 30fps", 2560, 1440, 30),
    FHD("1080P 流畅 · 60fps", 1920, 1080, 60);

    final String label;
    final int width;
    final int height;
    final int fps;

    VideoProfile(String label, int width, int height, int fps) {
        this.label = label;
        this.width = width;
        this.height = height;
        this.fps = fps;
    }
}

package com.animus.romshelf;

import java.net.URI;
import java.util.Locale;

/** Policy for automatically fetched artwork; discovered AI URLs are untrusted input. */
final class ArtworkUrlPolicy {
    private static final String ART_HOST = "thumbnails.libretro.com";
    static final String GBA_COVER_PATH = "/libretro-thumbnails/Nintendo_-_Game_Boy_Advance/master/Named_Boxarts/";

    private ArtworkUrlPolicy() { }

    static boolean isAllowedImageUrl(String value) {
        URI uri = httpsUri(value);
        if (uri == null) return false;
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (ART_HOST.equals(host)) return true;
        String path = uri.getPath();
        if (!"raw.githubusercontent.com".equals(host) || !path.startsWith(GBA_COVER_PATH)
            || uri.getRawQuery() != null || uri.getRawFragment() != null) return false;
        String filename = path.substring(GBA_COVER_PATH.length());
        return filename.indexOf('/') < 0 && filename.indexOf('\\') < 0
            && filename.chars().noneMatch(Character::isISOControl) && filename.endsWith(".png");
    }

    /** Source links are opened only after a user taps them; they are never fetched by the app. */
    static boolean isAllowedSourceUrl(String value) {
        return httpsUri(value) != null;
    }

    private static URI httpsUri(String value) {
        if (value == null || value.length() > 2048) return null;
        try {
            URI uri = new URI(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null ||
                uri.getUserInfo() != null || uri.getPort() != -1 && uri.getPort() != 443) return null;
            return uri;
        } catch (Exception ignored) {
            return null;
        }
    }
}

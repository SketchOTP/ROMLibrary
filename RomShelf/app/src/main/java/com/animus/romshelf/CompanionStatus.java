package com.animus.romshelf;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;
import org.json.JSONObject;

final class CompanionStatus {
    private static final int MAX_BYTES = 4096;

    private CompanionStatus() { }

    static String read(InputStream input) throws IOException, JSONException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[512];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > MAX_BYTES) throw new IOException("Report is too large");
            output.write(buffer, 0, count);
        }
        JSONObject report = new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
        if (!Integer.valueOf(1).equals(report.get("schema"))) throw new JSONException("Unsupported report");
        String profile = report.getString("provider");
        String provider = switch (profile) {
            case "codex" -> "Codex CLI";
            case "api-key" -> "API key";
            case "none" -> "Companion";
            default -> throw new JSONException("Unknown provider");
        };
        String code = report.getString("status");
        String expectedProfile = switch (code) {
            case "unconfigured", "invalid-config" -> "none";
            case "cli-missing", "sign-in-required", "signed-in", "different-login-mode", "check-failed" -> "codex";
            case "credentials-missing", "connected", "credentials-rejected", "unreachable", "endpoint-rejected" -> "api-key";
            default -> throw new JSONException("Unknown status");
        };
        if (!profile.equals(expectedProfile)) throw new JSONException("Status does not match provider");
        String status = switch (code) {
            case "signed-in" -> "signed in";
            case "connected" -> "connected";
            case "unconfigured" -> "not configured";
            case "invalid-config" -> "configuration invalid";
            case "cli-missing" -> "CLI missing";
            case "sign-in-required" -> "sign-in required";
            case "different-login-mode" -> "unexpected sign-in method";
            case "credentials-missing" -> "credential missing";
            case "credentials-rejected" -> "credential rejected";
            case "unreachable" -> "provider unreachable";
            case "endpoint-rejected" -> "endpoint rejected check";
            case "check-failed" -> "check failed";
            default -> throw new JSONException("Unknown status");
        };
        return provider + " · " + status;
    }
}

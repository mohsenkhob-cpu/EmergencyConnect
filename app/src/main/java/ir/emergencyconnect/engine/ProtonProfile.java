package ir.emergencyconnect.engine;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;

/** Only explicitly imported Android OpenVPN profiles anchored to Proton's CA. */
public final class ProtonProfile {
    private ProtonProfile() {}
    public static final int MAX_BYTES = 64 * 1024;
    public static final int MAX_PROFILES = 4;
    // From ProtonVPN/win-app, src/ProtonVPN.Vpn/Config/VpnCertConfig.cs.
    private static final Set<String> PROTON_CA = Set.of(
            "474792c86ca0e72f6c04ea87cbfd499da38c58f4466e7b258cdf67da34656e31",
            "a3705cd0790c8a665ae7e8e4269974c2ee318aed03cf0c7e860c2228cf17e4ab");
    private static final Set<String> ALLOWED = Set.of(
            "client","dev","dev-type","proto","remote","remote-random","remote-random-hostname",
            "resolv-retry","nobind","persist-key","persist-tun","persist-remote-ip",
            "cipher","auth","data-ciphers","data-ciphers-fallback","ncp-ciphers","tun-mtu",
            "mssfix","verb","mute","explicit-exit-notify","key-direction","fast-io","auth-nocache",
            "tls-client","tls-version-min","tls-cipher","tls-ciphersuites","reneg-sec","keepalive",
            "ping","ping-restart","ping-timer-rem","sndbuf","rcvbuf","remote-cert-tls",
            "verify-x509-name","auth-user-pass","pull","connect-retry","connect-retry-max","connect-timeout");
    public static String verified(String text) throws Exception {
        if (text == null || text.trim().isEmpty() || text.length() > MAX_BYTES || text.indexOf(0) >= 0)
            throw new IllegalArgumentException("Invalid profile");
        StringBuilder normalized = new StringBuilder(), ca = new StringBuilder();
        ArrayList<String> tags = new ArrayList<>();
        String block = null;
        int remotes = 0, auth = 0, serverCert = 0;
        for (String raw : text.replace("\r\n","\n").split("\n")) {
            String line = raw.trim();
            if (block != null) {
                if (line.equals("</" + block + ">")) {
                    normalized.append(line).append('\n');
                    block = null;
                    continue;
                }
                if (line.indexOf('<') >= 0 || line.indexOf('>') >= 0 || line.indexOf('\r') >= 0)
                    throw new IllegalArgumentException("Invalid inline block");
                normalized.append(line).append('\n');
                if ("ca".equals(block)) ca.append(line).append('\n');
                continue;
            }
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
            if (line.equals("<ca>") || line.equals("<tls-auth>") || line.equals("<tls-crypt>")) {
                block = line.substring(1,line.length()-1);
                if (tags.contains(block)) throw new IllegalArgumentException("Duplicate inline block");
                tags.add(block); normalized.append(line).append('\n'); continue;
            }
            if (!line.matches("[\\x20-\\x7e\\t]+") || line.indexOf('\\') >= 0)
                throw new IllegalArgumentException("Invalid profile option");
            String[] parts=line.split("[ \\t]+");
            String key=parts[0];
            if (line.equals("block-outside-dns") || line.equals("script-security 2")
                    || line.equals("setenv UV_IPV6 yes")) continue; // desktop hints; no scripts are run
            if (!ALLOWED.contains(key)) throw new IllegalArgumentException("Unsupported profile option");
            if (key.equals("auth-user-pass")) {
                if (parts.length != 1 || ++auth != 1) throw new IllegalArgumentException("Unexpected credentials");
            } else if (key.equals("remote-cert-tls")) {
                if (!line.matches("remote-cert-tls[ \\t]+server") || ++serverCert != 1)
                    throw new IllegalArgumentException("Missing server verification");
            } else if (key.equals("remote")) {
                if (parts.length < 2 || parts.length > 4 || !parts[1].matches("[a-zA-Z0-9.:-]{1,253}")
                        || (parts.length >= 3 && !parts[2].matches("[0-9]{1,5}"))
                        || (parts.length == 4 && !parts[3].matches("(tcp|tcp-client|udp)[46]?")))
                    throw new IllegalArgumentException("Invalid remote");
                if (++remotes > 32) throw new IllegalArgumentException("Too many endpoints");
            }
            normalized.append(line).append('\n');
        }
        if (block != null || auth != 1 || serverCert != 1 || remotes == 0 || ca.length() == 0)
            throw new IllegalArgumentException("Not a Proton OpenVPN profile");
        Collection<? extends Certificate> certificates = CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(ca.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        if (certificates.isEmpty()) throw new IllegalArgumentException("Missing CA");
        StringBuilder trustedPem = new StringBuilder();
        for (Certificate cert : certificates) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format(Locale.ROOT,"%02x",b & 0xff));
            if (!PROTON_CA.contains(hex.toString())) throw new IllegalArgumentException("Untrusted CA");
            trustedPem.append("-----BEGIN CERTIFICATE-----\n")
                .append(java.util.Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(cert.getEncoded()))
                .append("\n-----END CERTIFICATE-----\n");
        }
        String result = normalized.toString();
        int caStart = result.indexOf("<ca>\n") + 5;
        int caEnd = result.indexOf("</ca>\n", caStart);
        return result.substring(0,caStart) + trustedPem + result.substring(caEnd);
    }
}

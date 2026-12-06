package ir.emergencyconnect.engine;

import org.junit.Test;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.Assert.*;

public class ProtonProfileTest {
    private static String config() throws Exception {
        try (InputStream ca = ProtonProfileTest.class.getResourceAsStream("/proton-root-ca.pem")) {
            return "client\ndev tun\nproto tcp\nremote vpn.example.org 443\nremote-cert-tls server\n"
                    + "auth-user-pass\n<ca>\n" + new String(ca.readAllBytes(), StandardCharsets.US_ASCII)
                    + "</ca>\n";
        }
    }
    @Test public void acceptsAndNormalizesPinnedCa() throws Exception {
        String verified = ProtonProfile.verified(config().replace("\n","\r\n"));
        assertTrue(verified.contains("remote-cert-tls server"));
        assertEquals(verified, ProtonProfile.verified(verified));
    }
    @Test public void rejectsNoTLSVerification() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> ProtonProfile.verified(config().replace("remote-cert-tls server\n","")));
    }
    @Test public void rejectsRedirectedTrustAndProxy() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> ProtonProfile.verified(config() + "capath /tmp\n"));
        assertThrows(IllegalArgumentException.class, () -> ProtonProfile.verified(config() + "http-proxy vpn.example.org 443\n"));
        assertThrows(IllegalArgumentException.class, () -> ProtonProfile.verified(config() + "up /tmp/run\n"));
    }
    @Test public void rejectsPasswordFile() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> ProtonProfile.verified(config().replace("auth-user-pass\n","auth-user-pass password.txt\n")));
    }
}

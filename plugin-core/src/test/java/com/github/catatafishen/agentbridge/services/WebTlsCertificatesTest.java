package com.github.catatafishen.agentbridge.services;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebTlsCertificatesTest {

    // ── buildSubjectAlternativeNames ─────────────────────────────────────────

    @Test
    void subjectAlternativeNames_withoutLanAddressesAreTheLocalNamesOnly() {
        assertEquals("dns:localhost,dns:agentbridge.local,ip:127.0.0.1,ip:127.0.1.1",
            WebTlsCertificates.buildSubjectAlternativeNames(List.of()));
    }

    @Test
    void subjectAlternativeNames_appendEveryLanAddressInOrder() {
        assertEquals("dns:localhost,dns:agentbridge.local,ip:127.0.0.1,ip:127.0.1.1,ip:192.168.1.5,ip:10.0.0.1",
            WebTlsCertificates.buildSubjectAlternativeNames(List.of("192.168.1.5", "10.0.0.1")));
    }

    // ── keystores ────────────────────────────────────────────────────────────

    @Test
    void generateCaCertificate_createsLoadableKeystore(@TempDir Path tempDir) throws Exception {
        String password = "test-password";
        Path caKeystore = tempDir.resolve("ca.p12");

        Keytool.generateCaCertificate(caKeystore.toFile(), password);

        KeyStore keyStore = load(caKeystore, password);
        assertTrue(keyStore.containsAlias("ca"));
        assertNotNull(keyStore.getCertificate("ca"));
    }

    @Test
    void deleteCertificateStoresForCaRegeneration_removesStaleCaAndServerKeystores(@TempDir Path tempDir)
        throws Exception {

        Path caKeystore = tempDir.resolve("ca.p12");
        Path serverKeystore = tempDir.resolve("server.p12");
        Files.writeString(caKeystore, "stale CA keystore");
        Files.writeString(serverKeystore, "stale server keystore");

        WebTlsCertificates.deleteCertificateStoresForCaRegeneration(caKeystore.toFile(), serverKeystore.toFile());

        assertFalse(Files.exists(caKeystore));
        assertFalse(Files.exists(serverKeystore));
    }

    @Test
    void migrateKeystorePassword_preservesCertificateWithNewPassword(@TempDir Path tempDir) throws Exception {
        String legacyPassword = "agentbridge-ephemeral";
        String newPassword = "new-random-password";
        Path caKeystore = tempDir.resolve("ca.p12");
        Keytool.generateCaCertificate(caKeystore.toFile(), legacyPassword);
        Certificate certificateBeforeMigration = load(caKeystore, legacyPassword).getCertificate("ca");

        WebTlsCertificates.migrateKeystorePassword(caKeystore.toFile(), legacyPassword, newPassword);

        assertFalse(WebTlsCertificates.canLoadKeystore(caKeystore.toFile(), legacyPassword));
        assertTrue(WebTlsCertificates.canLoadKeystore(caKeystore.toFile(), newPassword));
        assertEquals(certificateBeforeMigration, load(caKeystore, newPassword).getCertificate("ca"));
    }

    private static KeyStore load(Path keystore, String password) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(keystore)) {
            keyStore.load(input, password.toCharArray());
        }
        return keyStore;
    }
}

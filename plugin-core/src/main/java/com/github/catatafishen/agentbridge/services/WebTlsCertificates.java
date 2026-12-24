package com.github.catatafishen.agentbridge.services;

import com.intellij.credentialStore.CredentialAttributes;
import com.intellij.credentialStore.Credentials;
import com.intellij.ide.passwordSafe.PasswordSafe;
import com.intellij.openapi.application.PathManager;
import com.intellij.openapi.diagnostic.Logger;
import org.jetbrains.annotations.NotNull;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The web server's TLS material: a long-lived CA that devices install from {@code /cert.crt},
 * and a short-lived server certificate signed by it and presented in the HTTPS handshake.
 *
 * <ul>
 *   <li>{@code ca.p12}: CA key pair and self-signed CA certificate (CA:TRUE).</li>
 *   <li>{@code server.p12}: server key pair and CA-signed certificate (CA:FALSE, serverAuth EKU,
 *       SANs for every LAN address).</li>
 * </ul>
 *
 * <p>The server certificate is regenerated when it no longer covers the machine's LAN addresses
 * or has the subject of an older format; the CA is kept so devices that trust it keep trusting
 * the server.</p>
 */
final class WebTlsCertificates {

    private static final Logger LOG = Logger.getInstance(WebTlsCertificates.class);

    private static final String KEYSTORE_PASSWORD_SERVICE = "AgentBridge/KeystorePassword";
    private static final String LEGACY_KEYSTORE_UNLOCK_VALUE = "agentbridge-ephemeral";
    // Must match the -dname in Keytool.generateServerKeyPair. Update both together.
    private static final String EXPECTED_SERVER_SUBJECT_CN = "CN=AgentBridge Server";
    private static final String EXPECTED_SERVER_SUBJECT_O = "O=AgentBridge";
    private static final String LOCAL_DNS_NAME = "agentbridge.local";
    private static final int SAN_TYPE_DNS = 2;
    private static final int SAN_TYPE_IP = 7;

    /**
     * The context for the HTTPS server and the CA certificate, PEM-encoded, for devices to install.
     */
    record Material(@NotNull SSLContext context, @NotNull String caCertificatePem) {
    }

    private WebTlsCertificates() {
    }

    /**
     * Loads the certificates from the plugin's config directory, creating or renewing them first
     * when needed.
     */
    static @NotNull Material load() throws GeneralSecurityException, IOException {
        Path pluginDir = pluginDir();
        File caKsFile = pluginDir.resolve("ca.p12").toFile();
        File serverKsFile = pluginDir.resolve("server.p12").toFile();

        List<String> localIps = localIpv4Addresses();

        String ksPassword = prepareKeystorePassword(pluginDir, caKsFile, serverKsFile);
        boolean caNeedsRegen = !caKsFile.exists() || !canLoadKeystore(caKsFile, ksPassword);
        boolean serverNeedsRegen = caNeedsRegen
            || !serverKsFile.exists()
            || !canLoadKeystore(serverKsFile, ksPassword)
            || !serverCertCoversAllIps(serverKsFile, localIps, ksPassword)
            || !serverCertHasExpectedSubject(serverKsFile, ksPassword);

        if (caNeedsRegen) {
            LOG.info("[WebTls] Generating new CA + server certificates");
            Files.createDirectories(pluginDir);
            deleteCertificateStoresForCaRegeneration(caKsFile, serverKsFile);
            Keytool.generateCaCertificate(caKsFile, ksPassword);
            generateServerCert(pluginDir, caKsFile, serverKsFile, localIps, ksPassword);
        } else if (serverNeedsRegen) {
            // Preserve existing CA so devices that already installed it keep trusting us.
            LOG.info("[WebTls] Regenerating server certificate only (CA unchanged)");
            Files.deleteIfExists(serverKsFile.toPath());
            Files.createDirectories(pluginDir);
            generateServerCert(pluginDir, caKsFile, serverKsFile, localIps, ksPassword);
        }

        byte[] derBytes = loadKeystore(caKsFile, ksPassword).getCertificate(Keytool.ALIAS_CA).getEncoded();
        String pem = "-----BEGIN CERTIFICATE-----\n"
            + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(derBytes)
            + "\n-----END CERTIFICATE-----\n";

        KeyStore serverKs = loadKeystore(serverKsFile, ksPassword);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(serverKs, ksPassword.toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return new Material(ctx, pem);
    }

    /**
     * The machine's non-loopback IPv4 addresses, for the certificate's SANs and the pairing URL.
     */
    static @NotNull List<String> localIpv4Addresses() {
        List<String> ips = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            // Documented to return null when the machine has no network interfaces at all.
            if (ifaces == null) return ips;
            for (NetworkInterface ni : Collections.list(ifaces)) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        ips.add(addr.getHostAddress());
                    }
                }
            }
        } catch (Exception e) {
            LOG.warn("[WebTls] Could not enumerate network interfaces", e);
        }
        return ips;
    }

    static String buildSubjectAlternativeNames(List<String> localIps) {
        StringBuilder san = new StringBuilder("dns:localhost,dns:" + LOCAL_DNS_NAME + ",ip:127.0.0.1,ip:127.0.1.1");
        for (String ip : localIps) {
            san.append(",ip:").append(ip);
        }
        return san.toString();
    }

    private static Path pluginDir() {
        return Path.of(PathManager.getConfigPath(), "plugins", "intellij-copilot-plugin");
    }

    /**
     * Returns the keystore password, generating and persisting a random one if none is stored yet.
     * The password is kept in IntelliJ's PasswordSafe so it survives IDE restarts without being
     * committed to source code.
     */
    private static String getOrCreateKeystorePassword() {
        CredentialAttributes attrs = new CredentialAttributes(KEYSTORE_PASSWORD_SERVICE);
        Credentials creds = PasswordSafe.getInstance().get(attrs);
        if (creds != null) {
            String pwd = creds.getPasswordAsString();
            if (pwd != null && !pwd.isEmpty()) return pwd;
        }
        String newPwd = UUID.randomUUID().toString();
        PasswordSafe.getInstance().set(attrs, new Credentials("keystore", newPwd));
        return newPwd;
    }

    private static KeyStore loadKeystore(File ksFile, String password) throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance(Keytool.PKCS12_TYPE);
        try (FileInputStream fis = new FileInputStream(ksFile)) {
            ks.load(fis, password.toCharArray());
        }
        return ks;
    }

    static boolean canLoadKeystore(File ksFile, String password) {
        try {
            loadKeystore(ksFile, password);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String prepareKeystorePassword(Path pluginDir, File caKsFile, File serverKsFile)
        throws IOException {

        String currentPassword = getOrCreateKeystorePassword();
        if (!caKsFile.exists() || canLoadKeystore(caKsFile, currentPassword)) {
            return currentPassword;
        }
        if (!canLoadKeystore(caKsFile, LEGACY_KEYSTORE_UNLOCK_VALUE)) {
            return currentPassword;
        }

        LOG.info("[WebTls] Migrating legacy TLS keystores to PasswordSafe-backed password");
        Files.createDirectories(pluginDir);
        migrateKeystorePassword(caKsFile, LEGACY_KEYSTORE_UNLOCK_VALUE, currentPassword);
        if (!serverKsFile.exists()) {
            return currentPassword;
        }
        if (canLoadKeystore(serverKsFile, LEGACY_KEYSTORE_UNLOCK_VALUE)) {
            migrateKeystorePassword(serverKsFile, LEGACY_KEYSTORE_UNLOCK_VALUE, currentPassword);
        } else if (!canLoadKeystore(serverKsFile, currentPassword)) {
            // The CA is preserved; a stale/unloadable server certificate can be regenerated from it.
            Files.deleteIfExists(serverKsFile.toPath());
        }
        return currentPassword;
    }

    static void migrateKeystorePassword(File keystoreFile, String oldPassword, String newPassword)
        throws IOException {

        try {
            char[] oldPasswordChars = oldPassword.toCharArray();
            char[] newPasswordChars = newPassword.toCharArray();
            KeyStore source = loadKeystore(keystoreFile, oldPassword);

            KeyStore migrated = KeyStore.getInstance(Keytool.PKCS12_TYPE);
            migrated.load(null, newPasswordChars);
            Enumeration<String> aliases = source.aliases();
            while (aliases.hasMoreElements()) {
                String alias = aliases.nextElement();
                if (source.isKeyEntry(alias)) {
                    Key key = source.getKey(alias, oldPasswordChars);
                    Certificate[] chain = source.getCertificateChain(alias);
                    migrated.setKeyEntry(alias, key, newPasswordChars, chain);
                } else if (source.isCertificateEntry(alias)) {
                    migrated.setCertificateEntry(alias, source.getCertificate(alias));
                }
            }
            replaceKeystoreAtomically(keystoreFile.toPath(), migrated, newPasswordChars);
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to migrate TLS keystore password for " + keystoreFile.getName(), e);
        }
    }

    private static void replaceKeystoreAtomically(Path keystorePath, KeyStore migrated, char[] password)
        throws IOException, GeneralSecurityException {

        Path tempFile = Files.createTempFile(keystorePath.getParent(), keystorePath.getFileName().toString(), ".tmp");
        try {
            try (OutputStream output = Files.newOutputStream(tempFile)) {
                migrated.store(output, password);
            }
            try {
                Files.move(tempFile, keystorePath, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, keystorePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    static void deleteCertificateStoresForCaRegeneration(File caKsFile, File serverKsFile) throws IOException {
        Files.deleteIfExists(serverKsFile.toPath());
        Files.deleteIfExists(caKsFile.toPath());
    }

    /**
     * Creates the server key pair and its certificate, signed by the existing CA.
     */
    private static void generateServerCert(
        Path pluginDir,
        File caKsFile,
        File serverKsFile,
        List<String> localIps,
        String ksPassword) throws IOException {

        File caExportFile = pluginDir.resolve("ca-export.der").toFile();
        File serverCsrFile = pluginDir.resolve("server.csr").toFile();
        File serverCerFile = pluginDir.resolve("server.cer").toFile();

        try {
            Keytool.generateServerKeyPair(serverKsFile, ksPassword);
            Keytool.generateServerCertificateChain(caKsFile, serverKsFile, caExportFile, serverCsrFile, serverCerFile,
                buildSubjectAlternativeNames(localIps), ksPassword);
        } finally {
            Files.deleteIfExists(caExportFile.toPath());
            Files.deleteIfExists(serverCsrFile.toPath());
            Files.deleteIfExists(serverCerFile.toPath());
        }
    }

    private static boolean serverCertCoversAllIps(File serverKsFile, List<String> requiredIps, String ksPassword) {
        if (requiredIps.isEmpty()) return true;
        try {
            Certificate cert = loadKeystore(serverKsFile, ksPassword).getCertificate(Keytool.ALIAS_SERVER);
            if (!(cert instanceof X509Certificate x509)) return false;
            Collection<List<?>> sans = x509.getSubjectAlternativeNames();
            if (sans == null) return false;
            Set<String> certIps = new HashSet<>();
            for (List<?> san : sans) {
                if (san.get(0) instanceof Integer type && type == SAN_TYPE_IP) {
                    certIps.add((String) san.get(1));
                }
            }
            return certIps.containsAll(requiredIps);
        } catch (Exception e) {
            LOG.warn("[WebTls] Could not read server certificate SANs", e);
            return false;
        }
    }

    /**
     * Returns {@code true} if the server keystore contains a cert with the expected subject and
     * {@code agentbridge.local} DNS SAN. Detects keystores from older single-cert format.
     */
    private static boolean serverCertHasExpectedSubject(File serverKsFile, String ksPassword) {
        try {
            Certificate cert = loadKeystore(serverKsFile, ksPassword).getCertificate(Keytool.ALIAS_SERVER);
            if (!(cert instanceof X509Certificate x509)) return false;
            String subject = x509.getSubjectX500Principal().getName();
            if (!subject.contains(EXPECTED_SERVER_SUBJECT_CN) || !subject.contains(EXPECTED_SERVER_SUBJECT_O)) {
                return false;
            }
            Collection<List<?>> sans = x509.getSubjectAlternativeNames();
            if (sans == null) return false;
            for (List<?> san : sans) {
                if (san.get(0) instanceof Integer type && type == SAN_TYPE_DNS && LOCAL_DNS_NAME.equals(san.get(1))) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            LOG.warn("[WebTls] Could not read server certificate subject", e);
            return false;
        }
    }
}

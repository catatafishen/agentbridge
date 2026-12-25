package com.github.catatafishen.agentbridge.services;

import com.intellij.openapi.diagnostic.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Runs the JDK's {@code keytool} to create the web server's CA and server certificates, so no
 * crypto library is needed. Every command fails with an {@link IOException} carrying keytool's
 * output when it exits non-zero or hangs.
 */
final class Keytool {

    private static final Logger LOG = Logger.getInstance(Keytool.class);

    static final String PKCS12_TYPE = "PKCS12";
    static final String ALIAS_CA = "ca";
    static final String ALIAS_SERVER = "server";

    private static final String KEYTOOL_CMD = "keytool";
    private static final String KT_GENKEYPAIR = "-genkeypair";
    private static final String KT_ALIAS = "-alias";
    private static final String KT_KEYALG = "-keyalg";
    private static final String KT_KEYSIZE = "-keysize";
    private static final String KT_VALIDITY = "-validity";
    private static final String KT_KEYSTORE = "-keystore";
    private static final String KT_STORETYPE = "-storetype";
    private static final String KT_STOREPASS = "-storepass";
    private static final String KT_KEYPASS = "-keypass";
    private static final String KT_DNAME = "-dname";
    private static final String KT_EXT = "-ext";
    private static final String KT_FILE = "-file";
    private static final String KT_NOPROMPT = "-noprompt";
    private static final String KT_IMPORTCERT = "-importcert";
    private static final long KEYTOOL_TIMEOUT_SECONDS = 120;
    private static final long PROCESS_TERMINATION_TIMEOUT_SECONDS = 2;
    private static final int MAX_PROCESS_OUTPUT_CHARS = 4096;

    private Keytool() {
    }

    static void generateCaCertificate(File caKsFile, String ksPassword) throws IOException {
        run(new String[]{
            KEYTOOL_CMD, KT_GENKEYPAIR,
            KT_ALIAS, ALIAS_CA,
            KT_KEYALG, "RSA", KT_KEYSIZE, "4096", KT_VALIDITY, "3650",
            KT_KEYSTORE, caKsFile.getAbsolutePath(), KT_STORETYPE, PKCS12_TYPE,
            KT_STOREPASS, ksPassword, KT_KEYPASS, ksPassword,
            KT_DNAME, "CN=AgentBridge CA, O=AgentBridge, C=FI",
            KT_EXT, "BC:critical=ca:true",
            KT_EXT, "KU:critical=keyCertSign,cRLSign"
        });
    }

    /**
     * Must match {@link WebTlsCertificates}'s expected server subject. Update both together.
     */
    static void generateServerKeyPair(File serverKsFile, String ksPassword) throws IOException {
        run(new String[]{
            KEYTOOL_CMD, KT_GENKEYPAIR,
            KT_ALIAS, ALIAS_SERVER,
            KT_KEYALG, "RSA", KT_KEYSIZE, "2048", KT_VALIDITY, "397",
            KT_KEYSTORE, serverKsFile.getAbsolutePath(), KT_STORETYPE, PKCS12_TYPE,
            KT_STOREPASS, ksPassword, KT_KEYPASS, ksPassword,
            KT_DNAME, "CN=AgentBridge Server, O=AgentBridge, C=FI"
        });
    }

    /**
     * Signs the server key with the CA and puts the chain in the server keystore. The three work
     * files are the caller's to delete.
     */
    static void generateServerCertificateChain(
        File caKsFile,
        File serverKsFile,
        File caExportFile,
        File serverCsrFile,
        File serverCerFile,
        String subjectAlternativeNames,
        String ksPassword) throws IOException {

        generateServerCertificateRequest(serverKsFile, serverCsrFile, ksPassword);
        signServerCertificate(caKsFile, serverCsrFile, serverCerFile, subjectAlternativeNames, ksPassword);
        exportCaCertificate(caKsFile, caExportFile, ksPassword);
        importCaCertificate(serverKsFile, caExportFile, ksPassword);
        importSignedServerCertificate(serverKsFile, serverCerFile, ksPassword);
    }

    private static void generateServerCertificateRequest(File serverKsFile, File serverCsrFile, String ksPassword)
        throws IOException {

        run(new String[]{
            KEYTOOL_CMD, "-certreq",
            KT_ALIAS, ALIAS_SERVER,
            KT_KEYSTORE, serverKsFile.getAbsolutePath(), KT_STORETYPE, PKCS12_TYPE,
            KT_STOREPASS, ksPassword,
            KT_FILE, serverCsrFile.getAbsolutePath()
        });
    }

    private static void signServerCertificate(
        File caKsFile,
        File serverCsrFile,
        File serverCerFile,
        String subjectAlternativeNames,
        String ksPassword) throws IOException {

        run(new String[]{
            KEYTOOL_CMD, "-gencert",
            KT_ALIAS, ALIAS_CA,
            KT_KEYSTORE, caKsFile.getAbsolutePath(), KT_STORETYPE, PKCS12_TYPE,
            KT_STOREPASS, ksPassword,
            "-infile", serverCsrFile.getAbsolutePath(),
            "-outfile", serverCerFile.getAbsolutePath(),
            KT_VALIDITY, "397",
            KT_EXT, "SAN=" + subjectAlternativeNames,
            KT_EXT, "EKU=serverAuth",
            KT_EXT, "BC:critical=ca:false"
        });
    }

    private static void exportCaCertificate(File caKsFile, File caExportFile, String ksPassword) throws IOException {
        run(new String[]{
            KEYTOOL_CMD, "-exportcert",
            KT_ALIAS, ALIAS_CA,
            KT_KEYSTORE, caKsFile.getAbsolutePath(), KT_STORETYPE, PKCS12_TYPE,
            KT_STOREPASS, ksPassword,
            KT_FILE, caExportFile.getAbsolutePath()
        });
    }

    private static void importCaCertificate(File serverKsFile, File caExportFile, String ksPassword)
        throws IOException {

        run(new String[]{
            KEYTOOL_CMD, KT_IMPORTCERT,
            KT_ALIAS, ALIAS_CA,
            KT_KEYSTORE, serverKsFile.getAbsolutePath(), KT_STORETYPE, PKCS12_TYPE,
            KT_STOREPASS, ksPassword,
            KT_FILE, caExportFile.getAbsolutePath(),
            KT_NOPROMPT, "-trustcacerts"
        });
    }

    private static void importSignedServerCertificate(File serverKsFile, File serverCerFile, String ksPassword)
        throws IOException {

        run(new String[]{
            KEYTOOL_CMD, KT_IMPORTCERT,
            KT_ALIAS, ALIAS_SERVER,
            KT_KEYSTORE, serverKsFile.getAbsolutePath(), KT_STORETYPE, PKCS12_TYPE,
            KT_STOREPASS, ksPassword,
            KT_FILE, serverCerFile.getAbsolutePath(),
            KT_NOPROMPT
        });
    }

    /**
     * Resolves the path to the {@code keytool} executable bundled with the running JDK.
     * Using {@code java.home} guarantees we find it even when the JDK {@code bin/} directory
     * is not on the system {@code PATH} (common on Linux/macOS developer machines where
     * only the {@code java} launcher is symlinked into {@code /usr/bin}).
     */
    private static String keytoolPath() {
        return System.getProperty("java.home")
            + File.separator + "bin"
            + File.separator + KEYTOOL_CMD;
    }

    private static void run(String[] cmd) throws IOException {
        cmd[0] = keytoolPath();
        runProcess("keytool " + cmd[1], cmd, KEYTOOL_TIMEOUT_SECONDS);
    }

    static void runProcess(String operation, String[] cmd, long timeoutSeconds) throws IOException {
        Process process = new ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start();
        ProcessOutput output = new ProcessOutput();
        Thread outputReader = startOutputCapture(process, output);
        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(operation + " interrupted", e);
        }

        if (!finished) {
            terminateProcess(process, operation);
            waitForOutputReader(outputReader, operation);
            throw new IOException(operation + " timed out after " + timeoutSeconds + " seconds"
                + formatProcessOutput(output));
        }

        waitForOutputReader(outputReader, operation);
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            throw new IOException(operation + " failed with exit code " + exitCode + formatProcessOutput(output));
        }
    }

    private static Thread startOutputCapture(Process process, ProcessOutput output) {
        Thread outputReader = new Thread(() -> captureProcessOutput(process, output),
            "agentbridge-process-output");
        outputReader.setDaemon(true);
        outputReader.start();
        return outputReader;
    }

    private static void captureProcessOutput(Process process, ProcessOutput output) {
        try (InputStream input = process.getInputStream()) {
            byte[] buffer = new byte[8192];
            int bytesRead;
            while ((bytesRead = input.read(buffer)) != -1) {
                output.write(buffer, 0, bytesRead);
            }
        } catch (IOException e) {
            LOG.warn("[Keytool] Could not capture process output", e);
        }
    }

    private static void terminateProcess(Process process, String operation) throws IOException {
        process.destroy();
        try {
            if (!process.waitFor(PROCESS_TERMINATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException(operation + " interrupted while terminating timed-out process", e);
        }
    }

    private static void waitForOutputReader(Thread outputReader, String operation) throws IOException {
        try {
            outputReader.join(TimeUnit.SECONDS.toMillis(PROCESS_TERMINATION_TIMEOUT_SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(operation + " interrupted while collecting process output", e);
        }
        if (outputReader.isAlive()) {
            LOG.warn("[Keytool] Timed out while collecting process output for " + operation);
        }
    }

    private static String formatProcessOutput(ProcessOutput output) {
        String trimmed = output.text().trim();
        if (trimmed.isEmpty()) {
            return ": no process output";
        }
        if (trimmed.length() > MAX_PROCESS_OUTPUT_CHARS) {
            trimmed = trimmed.substring(0, MAX_PROCESS_OUTPUT_CHARS) + "...";
        }
        return ": " + trimmed;
    }

    private static final class ProcessOutput {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        synchronized void write(byte[] buffer, int offset, int length) {
            bytes.write(buffer, offset, length);
        }

        synchronized String text() {
            return bytes.toString(StandardCharsets.UTF_8);
        }
    }
}

package bobcrew.ci;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Throwaway TLS certificates for the job, made with the JDK's {@code keytool} (always there, unlike openssl) and
 * written as PEM, which the server and the UI take: the certificate, and its key as PKCS#8, readable by this user only.
 * Each is self-signed, so it is its own CA for whoever trusts it.
 */
final class Certificates {

    private static final Pattern IP = Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,3}){3}|[0-9a-fA-F:]*:[0-9a-fA-F:]+");

    /** A certificate and its key, in PEM files. */
    record Pem(Path certificate, Path privateKey) {
    }

    private Certificates() {
    }

    /**
     * Makes a self-signed certificate for these host names and addresses (the first one is its subject).
     * @param name the files' base name in {@code directory}
     */
    static Pem selfSigned(Path directory, String name, List<String> hosts) throws IOException, GeneralSecurityException {
        String password = HexFormat.of().formatHex(new SecureRandom().generateSeed(16));
        Path store = directory.resolve(name + ".p12");
        List<String> san = new ArrayList<>();
        for (String host : hosts) {
            san.add((IP.matcher(host).matches() ? "ip:" : "dns:") + host);
        }
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "30",
                "-dname", "CN=" + hosts.get(0), "-ext", "san=" + String.join(",", san), "-storetype", "PKCS12",
                "-keystore", store.toString(), "-storepass", password, "-keypass", password)
            .redirectErrorStream(true)
            .start();
        String output = new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            if (keytool.waitFor() != 0) {
                throw new IOException("keytool failed: " + output.strip());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keyStore.load(in, password.toCharArray());
        }
        Files.delete(store);
        Path certificate = directory.resolve(name + ".crt");
        Path privateKey = directory.resolve(name + ".key");
        Files.writeString(certificate, pem("CERTIFICATE", keyStore.getCertificate(name).getEncoded()));
        Files.createFile(privateKey, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(privateKey, pem("PRIVATE KEY", keyStore.getKey(name, password.toCharArray()).getEncoded()));
        return new Pem(certificate, privateKey);
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    static List<X509Certificate> read(Path pem) throws IOException, GeneralSecurityException {
        List<X509Certificate> certificates = new ArrayList<>();
        try (InputStream in = Files.newInputStream(pem)) {
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                certificates.add((X509Certificate) certificate);
            }
        }
        if (certificates.isEmpty()) {
            throw new IOException("No certificate in " + pem);
        }
        return certificates;
    }

    /** The SHA-256 fingerprint of the file's first certificate, as browsers show it. */
    static String fingerprint(Path pem) throws IOException, GeneralSecurityException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(read(pem).get(0).getEncoded());
        return HexFormat.ofDelimiter(":").withUpperCase().formatHex(digest);
    }

    /** TLS that trusts the certificates of this file, and nothing else. */
    static SSLContext trusting(Path pem) throws IOException, GeneralSecurityException {
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        int i = 0;
        for (X509Certificate certificate : read(pem)) {
            trusted.setCertificateEntry("trusted-" + i++, certificate);
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }
}

package bobcrew.ci;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CertificatesTest {

    @TempDir
    Path directory;

    @Test
    void makesASelfSignedCertificateForTheNamesWithAPrivateKey() throws Exception {
        Certificates.Pem pem = Certificates.selfSigned(directory, "ui", List.of("ci.example", "localhost", "127.0.0.1"));
        var certificate = Certificates.read(pem.certificate()).get(0);
        assertThat(certificate.getSubjectX500Principal().getName()).isEqualTo("CN=ci.example");
        assertThat(certificate.getSubjectAlternativeNames().stream().map(name -> String.valueOf(name.get(1))).toList())
            .containsExactlyInAnyOrder("ci.example", "localhost", "127.0.0.1");
        assertThat(Files.getPosixFilePermissions(pem.privateKey())).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        String key = Files.readString(pem.privateKey()).replaceAll("-----[A-Z ]+-----|\\s", "");
        KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(key)));
        assertThat(Certificates.fingerprint(pem.certificate())).matches("([0-9A-F]{2}:){31}[0-9A-F]{2}");
        assertThat(Certificates.trusting(pem.certificate())).isNotNull();
        assertThat(directory.resolve("ui.p12")).doesNotExist();
    }
}

import com.android.apksig.ApkSigner;
import java.io.File;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.Date;
import sun.security.x509.*;

public class SignDiaryApk {
    public static void main(String[] args) throws Exception {
        File in = new File(args[0]);
        File out = new File(args[1]);

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        PrivateKey pk = kp.getPrivate();
        X509Certificate cert = selfSigned(kp);

        ApkSigner.SignerConfig signer = new ApkSigner.SignerConfig.Builder(
                "CERT", pk, Collections.singletonList(cert)).build();
        ApkSigner signerTool = new ApkSigner.Builder(Collections.singletonList(signer))
                .setInputApk(in)
                .setOutputApk(out)
                .setMinSdkVersion(26)
                .setV1SigningEnabled(false)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .build();
        signerTool.sign();
        System.out.println("SIGNED " + out.getAbsolutePath() + " " + out.length());
    }

    static X509Certificate selfSigned(KeyPair kp) throws Exception {
        X500Name name = new X500Name("CN=Diary, OU=Personal, O=Diary, L=CN, ST=CN, C=CN");
        X509CertInfo info = new X509CertInfo();
        Date now = new Date();
        Date from = new Date(now.getTime() - 86400000L);
        Date to = new Date(now.getTime() + 3650L * 86400000L);
        info.set(X509CertInfo.VERSION, new CertificateVersion(CertificateVersion.V3));
        info.set(X509CertInfo.SERIAL_NUMBER, new CertificateSerialNumber(new BigInteger(64, new SecureRandom())));
        AlgorithmId algo = new AlgorithmId(sun.security.util.ObjectIdentifier.of("1.2.840.113549.1.1.11"));
        info.set(X509CertInfo.ALGORITHM_ID, new CertificateAlgorithmId(algo));
        info.set(X509CertInfo.SUBJECT, name);
        info.set(X509CertInfo.ISSUER, name);
        info.set(X509CertInfo.VALIDITY, new CertificateValidity(from, to));
        info.set(X509CertInfo.KEY, new CertificateX509Key(kp.getPublic()));
        info.set(X509CertInfo.EXTENSIONS, new CertificateExtensions());
        X509CertImpl impl = new X509CertImpl(info);
        impl.sign(kp.getPrivate(), "SHA256withRSA");
        return impl;
    }
}

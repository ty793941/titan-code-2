package com.sunbox.governance.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

final class CiReportSignature {
    private CiReportSignature() {}

    static boolean valid(String publicKey, String repository, String candidate, String runId,
            int total, int failures, String signature) {
        if (publicKey == null || failures > total) {
            return false;
        }
        try {
            var decoder = Base64.getDecoder();
            var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(decoder.decode(publicKey)));
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            String message = "titan-ci-v1\n%s\n%s\n%s\n%d\n%d\n".formatted(repository, candidate, runId, total, failures);
            verifier.update(message.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(decoder.decode(signature));
        } catch (GeneralSecurityException | IllegalArgumentException error) {
            return false;
        }
    }
}

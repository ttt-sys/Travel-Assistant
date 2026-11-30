package cn.travelcopilot.expenseagent;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 受信任主服务的短时委派扩展：签名绑定身份、时间与完整请求，正文不能覆盖授权身份。 */
@Component
public class DelegationVerifier {
    public record Principal(String organizationId, String ownerId) {}

    private final String token;
    private final String signingKey;

    public DelegationVerifier(
            @Value("${agent.token}") String token,
            @Value("${agent.signing-key}") String signingKey) {
        if (token.length() < 32 || signingKey.length() < 32)
            throw new IllegalStateException("A2A service credentials are required");
        this.token = token;
        this.signingKey = signingKey;
    }

    /** 返回经签名验证的作用域；失败由HTTP边界映射为401，不泄露哪一项身份存在。 */
    Principal verify(HttpServletRequest request, byte[] body, long nowMillis) {
        String authorization = request.getHeader("Authorization");
        String organization = request.getHeader("X-Travel-Organization");
        String owner = request.getHeader("X-Travel-Owner");
        String timestamp = request.getHeader("X-Travel-Timestamp");
        String supplied = request.getHeader("X-Travel-Signature");
        if (!same("Bearer " + token, authorization)
                || organization == null
                || !organization.matches("[a-zA-Z0-9-]{1,36}")
                || !ExpenseAnalysis.isUuid(owner)
                || timestamp == null
                || !timestamp.matches("[0-9]{13}")
                || supplied == null
                || !supplied.matches("[a-f0-9]{64}"))
            throw new SecurityException("Invalid service delegation");
        if (Math.abs(nowMillis - Long.parseLong(timestamp)) > 60000)
            throw new SecurityException("Expired service delegation");
        String payload = organization + "\n" + owner + "\n" + timestamp + "\n" + sha256(body);
        if (!same(sign(signingKey, payload), supplied))
            throw new SecurityException("Invalid service delegation");
        return new Principal(organization, owner);
    }

    static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    static String sign(String key, String content) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private boolean same(String expected, String actual) {
        return actual != null
                && MessageDigest.isEqual(
                        expected.getBytes(StandardCharsets.UTF_8),
                        actual.getBytes(StandardCharsets.UTF_8));
    }
}

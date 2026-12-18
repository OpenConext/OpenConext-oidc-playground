package playground.api;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import lombok.SneakyThrows;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.ParseException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A mock of a trusted Authorization Server (AS) to test the proxied token introspection (AARC-G052) of oidcng.
 * <p>
 * The playground mints access tokens as if they were issued by this AS, and serves the JWKS and the introspection
 * endpoint that oidcng calls for these tokens. Point the <code>proxied-token-introspection.trusted-authorization-servers</code>
 * of oidcng to the values of the <code>/mock-as/config</code> endpoint.
 * <p>
 * Every minted token has a {@link Scenario} that determines either how the token is built (and therefore rejected by
 * oidcng before the AS is called) or how the introspection endpoint of this AS responds.
 */
@RestController
public class MockAuthorizationServer {

    private static final Log LOG = LogFactory.getLog(MockAuthorizationServer.class);

    static final String UNTRUSTED_ISSUER = "https://untrusted.example.org";
    static final String OTHER_ISSUER = "https://other-issuer.example.org";
    static final int SLOW_MILLIS = 6_000;

    private static final int MAX_TOKENS = 1_000;
    private static final int MAX_CALLS = 50;

    private final String issuer;
    private final String clientId;
    private final String secret;

    private final RSAKey rsaKey;
    private final ECKey ecKey;
    //Never published in the JWKS
    private final RSAKey unknownRsaKey;
    private final byte[] hmacSecret;

    //Bounded in insertion order, every get and put is atomic
    private final Map<String, Scenario> scenarios = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Scenario> eldest) {
            return size() > MAX_TOKENS;
        }
    });

    private final Deque<Map<String, Object>> calls = new ArrayDeque<>();

    public MockAuthorizationServer(@Value("${mock_as.issuer}") String issuer,
                                   @Value("${mock_as.client_id}") String clientId,
                                   @Value("${mock_as.secret}") String secret) throws JOSEException {
        this.issuer = issuer;
        this.clientId = clientId;
        this.secret = secret;
        //Random key ID's, oidcng caches the keys by kid and only refreshes the JWKS for an unknown kid
        this.rsaKey = new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).keyUse(KeyUse.SIGNATURE)
            .algorithm(JWSAlgorithm.RS256).generate();
        this.ecKey = new ECKeyGenerator(Curve.P_256).keyID(UUID.randomUUID().toString()).keyUse(KeyUse.SIGNATURE)
            .algorithm(JWSAlgorithm.ES256).generate();
        this.unknownRsaKey = new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).keyUse(KeyUse.SIGNATURE)
            .algorithm(JWSAlgorithm.RS256).generate();
        this.hmacSecret = new byte[32];
        new SecureRandom().nextBytes(this.hmacSecret);
    }

    @GetMapping(value = "/mock-as/jwks", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> jwks() {
        return new JWKSet(List.of(rsaKey.toPublicJWK(), ecKey.toPublicJWK())).toJSONObject();
    }

    @GetMapping(value = "/mock-as/config", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> config() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("issuer", issuer);
        config.put("jwks-uri", jwksUri());
        config.put("introspection-uri", introspectionUri());
        config.put("client-id", clientId);
        //The secret is never exposed, it is the mock_as.secret of the playground configuration
        String yaml = String.join("\n",
            "features:",
            "  proxied-token-introspection: true",
            "proxied-token-introspection:",
            "  trusted-authorization-servers:",
            "    - issuer: " + issuer,
            "      jwks-uri: " + jwksUri(),
            "      introspection-uri: " + introspectionUri(),
            "      client-id: " + clientId,
            "      # The value of mock_as.secret in the application.yml of the playground",
            "      secret: ");
        Map<String, Object> wrapped = wrap(config, issuer + "/config");
        //Not part of the JSON result, the GUI shows it as text
        wrapped.put("oidcng_application_yml", yaml);
        return wrapped;
    }

    @GetMapping(value = "/mock-as/scenarios", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Map<String, Object>> scenarios() {
        return Arrays.stream(Scenario.values()).map(Scenario::toMap).toList();
    }

    @GetMapping(value = "/mock-as/calls", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> calls() {
        List<Map<String, Object>> result;
        synchronized (calls) {
            result = new ArrayList<>(calls);
        }
        return wrap(Map.of("calls", result), issuer + "/calls");
    }

    @PostMapping(value = "/foreign_token", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> foreignToken(@RequestBody Map<String, Object> body) throws JOSEException {
        Scenario scenario = Scenario.parse((String) body.get("scenario"));
        String jti = UUID.randomUUID().toString();
        String accessToken = mint(scenario, jti).serialize();
        scenarios.put(jti, scenario);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("foreign_access_token", accessToken);
        result.put("scenario", scenario.getValue());
        result.put("description", scenario.description);
        result.put("expected", scenario.expected);
        result.put("as_called", scenario.asCalled);
        return wrap(result, issuer + "/foreign_token");
    }

    @PostMapping(value = "/mock-as/introspect", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Object> introspect(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
                                             @RequestParam(value = "token", required = false) String token) throws InterruptedException {
        boolean authenticated = authenticated(authorization);
        SignedJWT signedJWT = parse(token);
        String jti = jti(signedJWT);
        Scenario scenario = scenario(signedJWT, jti);
        record(jti, scenario, authenticated);

        if (!authenticated) {
            LOG.warn("Mock AS introspect called with invalid client credentials");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"mock-as\"")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", "invalid_client"));
        }
        if (scenario == null) {
            LOG.info("Mock AS introspect for unknown token, returning active false");
            return json(Map.of("active", false));
        }
        LOG.info(String.format("Mock AS introspect for jti %s with scenario %s", jti, scenario.getValue()));
        return switch (scenario) {
            case INACTIVE -> json(Map.of("active", false));
            case WRONG_ISS -> json(claims(signedJWT, OTHER_ISSUER, "Bearer"));
            case NO_ISS -> json(claims(signedJWT, null, "Bearer"));
            case REFRESH_TOKEN_TYPE -> json(claims(signedJWT, issuer, "refresh_token"));
            case SERVER_ERROR -> ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", "server_error"));
            case NOT_JSON -> ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .body("<html><body>Not JSON</body></html>");
            case SLOW -> {
                Thread.sleep(SLOW_MILLIS);
                yield json(claims(signedJWT, issuer, "Bearer"));
            }
            case REDIRECT -> ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, introspectionUri())
                .build();
            default -> json(claims(signedJWT, issuer, "Bearer"));
        };
    }

    private SignedJWT mint(Scenario scenario, String jti) throws JOSEException {
        Instant now = Instant.now();
        Instant expiration = scenario == Scenario.EXPIRED ? now.minus(1, ChronoUnit.HOURS) : now.plus(1, ChronoUnit.HOURS);
        JWTClaimsSet claimsSet = new JWTClaimsSet.Builder()
            .issuer(scenario == Scenario.UNTRUSTED_ISSUER ? UNTRUSTED_ISSUER : issuer)
            .subject("urn:mock-as:person:jdoe")
            .audience("https://rs.example.org")
            .issueTime(Date.from(now.minus(scenario == Scenario.EXPIRED ? 2 : 0, ChronoUnit.HOURS)))
            .expirationTime(Date.from(expiration))
            .jwtID(jti)
            .claim("client_id", "mock-rp")
            .claim("scope", "openid profile eduperson_entitlement")
            .build();

        JWSAlgorithm algorithm = switch (scenario) {
            case ES256 -> JWSAlgorithm.ES256;
            case HS256 -> JWSAlgorithm.HS256;
            default -> JWSAlgorithm.RS256;
        };
        JOSEObjectType type = switch (scenario) {
            case TYP_JWT -> JOSEObjectType.JWT;
            case TYP_NONE -> null;
            case TYP_WRONG -> new JOSEObjectType("dpop+jwt");
            default -> new JOSEObjectType("at+jwt");
        };
        String keyId = switch (scenario) {
            case ES256 -> ecKey.getKeyID();
            case HS256 -> null;
            case UNKNOWN_KEY -> unknownRsaKey.getKeyID();
            default -> rsaKey.getKeyID();
        };
        JWSSigner signer = switch (scenario) {
            case ES256 -> new ECDSASigner(ecKey);
            case HS256 -> new MACSigner(hmacSecret);
            case UNKNOWN_KEY -> new RSASSASigner(unknownRsaKey);
            default -> new RSASSASigner(rsaKey);
        };
        JWSHeader header = new JWSHeader.Builder(algorithm).type(type).keyID(keyId).build();
        SignedJWT signedJWT = new SignedJWT(header, claimsSet);
        signedJWT.sign(signer);
        return signedJWT;
    }

    @SneakyThrows
    private Map<String, Object> claims(SignedJWT signedJWT, String responseIssuer, String tokenType) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("active", true);
        JWTClaimsSet claimsSet = signedJWT.getJWTClaimsSet();
        if (responseIssuer != null) {
            claims.put("iss", responseIssuer);
        }
        claims.put("sub", claimsSet.getSubject());
        claims.put("aud", claimsSet.getAudience());
        claims.put("client_id", claimsSet.getClaim("client_id"));
        claims.put("scope", claimsSet.getClaim("scope"));
        claims.put("exp", claimsSet.getExpirationTime().getTime() / 1000);
        claims.put("iat", claimsSet.getIssueTime().getTime() / 1000);
        claims.put("jti", claimsSet.getJWTID());
        claims.put("token_type", tokenType);
        claims.put("username", "jdoe");
        claims.put("eduperson_entitlement", List.of("urn:mace:example.org:mock-as:entitlement"));
        return claims;
    }

    private boolean authenticated(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            return false;
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(authorization.substring(6).trim()), StandardCharsets.UTF_8);
            int index = decoded.indexOf(':');
            if (index < 0) {
                return false;
            }
            //Client credentials are form-url-encoded in the Basic header, see RFC 6749 section 2.3.1
            String user = java.net.URLDecoder.decode(decoded.substring(0, index), StandardCharsets.UTF_8);
            String password = java.net.URLDecoder.decode(decoded.substring(index + 1), StandardCharsets.UTF_8);
            return constantTimeEquals(clientId, user) && constantTimeEquals(secret, password);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    private SignedJWT parse(String token) {
        if (token == null) {
            return null;
        }
        try {
            return SignedJWT.parse(token);
        } catch (ParseException e) {
            return null;
        }
    }

    private String jti(SignedJWT signedJWT) {
        if (signedJWT == null) {
            return null;
        }
        try {
            return signedJWT.getJWTClaimsSet().getJWTID();
        } catch (ParseException e) {
            return null;
        }
    }

    /**
     * @return the scenario of a token minted by us, and signed with one of our published keys
     */
    private Scenario scenario(SignedJWT signedJWT, String jti) {
        if (jti == null) {
            return null;
        }
        Scenario scenario = scenarios.get(jti);
        if (scenario == null) {
            return null;
        }
        try {
            JWSVerifier verifier = JWSAlgorithm.ES256.equals(signedJWT.getHeader().getAlgorithm()) ?
                new ECDSAVerifier(ecKey) : new RSASSAVerifier(rsaKey);
            return signedJWT.verify(verifier) ? scenario : null;
        } catch (JOSEException e) {
            return null;
        }
    }

    private void record(String jti, Scenario scenario, boolean authenticated) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("time", Instant.now().toString());
        call.put("jti", jti);
        call.put("scenario", scenario == null ? null : scenario.getValue());
        call.put("client_authenticated", authenticated);
        synchronized (calls) {
            calls.addFirst(call);
            while (calls.size() > MAX_CALLS) {
                calls.removeLast();
            }
        }
    }

    private ResponseEntity<Object> json(Map<String, Object> body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private Map<String, Object> wrap(Map<String, Object> result, String requestUrl) {
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("result", result);
        wrapped.put("request_url", requestUrl);
        return wrapped;
    }

    private String jwksUri() {
        return issuer + "/jwks";
    }

    private String introspectionUri() {
        return issuer + "/introspect";
    }

    enum Scenario {
        ACTIVE("Valid RS256 token, the AS returns active with all claims", "active", true),
        ES256("Valid ES256 token, the AS returns active with all claims", "active", true),
        TYP_JWT("Valid token with header typ JWT", "active", true),
        TYP_NONE("Valid token without a typ header", "active", true),
        NO_ISS("The AS response has no iss, oidcng adds it", "active, iss added", true),
        INACTIVE("The AS returns active false", "inactive", true),
        WRONG_ISS("The AS response has a different iss", "inactive", true),
        REFRESH_TOKEN_TYPE("The AS response has token_type refresh_token", "inactive", true),
        SERVER_ERROR("The AS returns a 500", "inactive", true),
        NOT_JSON("The AS returns HTML", "inactive", true),
        SLOW("The AS responds after 6 seconds, oidcng times out after 5", "inactive after ~5 s", true),
        REDIRECT("The AS returns a 302, oidcng must not follow it", "inactive, AS called once", true),
        EXPIRED("Token expired an hour ago", "inactive", false),
        UNKNOWN_KEY("Token signed with a key that is not in the JWKS", "inactive", false),
        HS256("Token signed with HMAC (symmetric)", "inactive", false),
        TYP_WRONG("Token with header typ dpop+jwt", "inactive", false),
        UNTRUSTED_ISSUER("Token with iss " + MockAuthorizationServer.UNTRUSTED_ISSUER + " that is not a trusted AS", "inactive", false);

        private final String description;
        private final String expected;
        private final boolean asCalled;

        Scenario(String description, String expected, boolean asCalled) {
            this.description = description;
            this.expected = expected;
            this.asCalled = asCalled;
        }

        String getValue() {
            return name().toLowerCase();
        }

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("value", getValue());
            map.put("description", description);
            map.put("expected", expected);
            map.put("as_called", asCalled);
            return map;
        }

        static Scenario parse(String value) {
            if (value == null || value.isBlank()) {
                return ACTIVE;
            }
            return Scenario.valueOf(value.trim().toUpperCase());
        }
    }
}

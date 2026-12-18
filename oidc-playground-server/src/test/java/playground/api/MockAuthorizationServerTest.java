package playground.api;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import io.restassured.common.mapper.TypeRef;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import org.junit.Test;
import playground.AbstractIntegrationTest;

import java.util.Date;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class MockAuthorizationServerTest extends AbstractIntegrationTest {

    private static final String ISSUER = "http://localhost:8079/oidc/api/mock-as";

    private final TypeRef<Map<String, Object>> mapTypeRef = new TypeRef<>() {
    };

    @Test
    public void jwks() throws Exception {
        JWKSet jwkSet = jwkSet();
        assertEquals(2, jwkSet.getKeys().size());
        RSAKey rsaKey = (RSAKey) jwkSet.getKeys().get(0);
        ECKey ecKey = (ECKey) jwkSet.getKeys().get(1);
        assertFalse(rsaKey.isPrivate());
        assertFalse(ecKey.isPrivate());
        assertNotEquals("play_key_id", rsaKey.getKeyID());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void config() {
        Map<String, Object> config = given().get("oidc/api/mock-as/config").as(mapTypeRef);
        Map<String, Object> result = (Map<String, Object>) config.get("result");
        assertEquals(ISSUER, result.get("issuer"));
        assertEquals(ISSUER + "/jwks", result.get("jwks-uri"));
        assertEquals(ISSUER + "/introspect", result.get("introspection-uri"));
        assertEquals("oidcng", result.get("client-id"));
        assertFalse(result.containsKey("secret"));
        String yaml = (String) config.get("oidcng_application_yml");
        assertTrue(yaml.contains("proxied-token-introspection: true"));
        assertTrue(yaml.contains("      client-id: oidcng\n"));
        //The secret of the mock AS is never exposed
        assertFalse(yaml.contains("secret: secret"));
    }

    @Test
    public void scenarios() {
        List<Map<String, Object>> scenarios = given().get("oidc/api/mock-as/scenarios").as(new TypeRef<>() {
        });
        assertEquals(MockAuthorizationServer.Scenario.values().length, scenarios.size());
        assertEquals("active", scenarios.get(0).get("value"));
    }

    @Test
    public void activeToken() throws Exception {
        SignedJWT signedJWT = mint("active");
        assertEquals(JWSAlgorithm.RS256, signedJWT.getHeader().getAlgorithm());
        assertEquals(new JOSEObjectType("at+jwt"), signedJWT.getHeader().getType());
        assertEquals(ISSUER, signedJWT.getJWTClaimsSet().getIssuer());
        assertTrue(signedJWT.getJWTClaimsSet().getExpirationTime().after(new Date()));
        RSAKey rsaKey = (RSAKey) jwkSet().getKeyByKeyId(signedJWT.getHeader().getKeyID());
        assertTrue(signedJWT.verify(new RSASSAVerifier(rsaKey)));

        Map<String, Object> claims = introspect(signedJWT.serialize(), "oidcng", "secret").as(mapTypeRef);
        assertEquals(true, claims.get("active"));
        assertEquals(ISSUER, claims.get("iss"));
        assertEquals("Bearer", claims.get("token_type"));
        assertEquals(signedJWT.getJWTClaimsSet().getSubject(), claims.get("sub"));
        assertEquals(signedJWT.getJWTClaimsSet().getJWTID(), claims.get("jti"));
    }

    @Test
    public void es256Token() throws Exception {
        SignedJWT signedJWT = mint("es256");
        assertEquals(JWSAlgorithm.ES256, signedJWT.getHeader().getAlgorithm());
        ECKey ecKey = (ECKey) jwkSet().getKeyByKeyId(signedJWT.getHeader().getKeyID());
        assertTrue(signedJWT.verify(new ECDSAVerifier(ecKey)));
        assertEquals(true, introspect(signedJWT.serialize(), "oidcng", "secret").as(mapTypeRef).get("active"));
    }

    @Test
    public void tokenScenarios() throws Exception {
        assertEquals(JOSEObjectType.JWT, mint("typ_jwt").getHeader().getType());
        assertNull(mint("typ_none").getHeader().getType());
        assertEquals(new JOSEObjectType("dpop+jwt"), mint("typ_wrong").getHeader().getType());
        assertEquals(JWSAlgorithm.HS256, mint("hs256").getHeader().getAlgorithm());
        assertTrue(mint("expired").getJWTClaimsSet().getExpirationTime().before(new Date()));
        assertEquals(MockAuthorizationServer.UNTRUSTED_ISSUER, mint("untrusted_issuer").getJWTClaimsSet().getIssuer());

        SignedJWT unknownKey = mint("unknown_key");
        JWK published = jwkSet().getKeyByKeyId(unknownKey.getHeader().getKeyID());
        assertNull(published);
        //Not signed by one of our published keys
        assertEquals(false, introspect(unknownKey.serialize(), "oidcng", "secret").as(mapTypeRef).get("active"));
    }

    @Test
    public void introspectScenarios() throws Exception {
        assertEquals(Map.of("active", false), introspect(mint("inactive").serialize(), "oidcng", "secret").as(mapTypeRef));

        Map<String, Object> wrongIss = introspect(mint("wrong_iss").serialize(), "oidcng", "secret").as(mapTypeRef);
        assertEquals(MockAuthorizationServer.OTHER_ISSUER, wrongIss.get("iss"));

        Map<String, Object> noIss = introspect(mint("no_iss").serialize(), "oidcng", "secret").as(mapTypeRef);
        assertEquals(true, noIss.get("active"));
        assertFalse(noIss.containsKey("iss"));

        Map<String, Object> refreshToken = introspect(mint("refresh_token_type").serialize(), "oidcng", "secret").as(mapTypeRef);
        assertEquals("refresh_token", refreshToken.get("token_type"));

        assertEquals(500, introspect(mint("server_error").serialize(), "oidcng", "secret").statusCode());

        Response notJson = introspect(mint("not_json").serialize(), "oidcng", "secret");
        assertEquals(200, notJson.statusCode());
        assertTrue(notJson.contentType().startsWith("text/html"));

        Response redirect = given().redirects().follow(false)
                .auth().preemptive().basic("oidcng", "secret")
                .contentType(ContentType.URLENC)
                .formParam("token", mint("redirect").serialize())
                .post("oidc/api/mock-as/introspect");
        assertEquals(302, redirect.statusCode());
        assertEquals(ISSUER + "/introspect", redirect.header("Location"));
    }

    @Test
    public void introspectRequiresClientAuthentication() throws Exception {
        String token = mint("active").serialize();
        assertEquals(401, introspect(token, "oidcng", "nope").statusCode());
        assertEquals(401, given()
                .contentType(ContentType.URLENC)
                .formParam("token", token)
                .post("oidc/api/mock-as/introspect")
                .statusCode());
    }

    @Test
    public void introspectUnknownToken() {
        assertEquals(Map.of("active", false), introspect("not-a-jwt", "oidcng", "secret").as(mapTypeRef));
    }

    @Test
    public void callsAreRecorded() throws Exception {
        SignedJWT signedJWT = mint("active");
        introspect(signedJWT.serialize(), "oidcng", "nope");

        Map<String, Object> result = result(given().get("oidc/api/mock-as/calls"));
        List<Map<String, Object>> calls = (List<Map<String, Object>>) result.get("calls");
        Map<String, Object> last = calls.get(0);
        assertEquals(signedJWT.getJWTClaimsSet().getJWTID(), last.get("jti"));
        assertEquals("active", last.get("scenario"));
        assertEquals(false, last.get("client_authenticated"));
    }

    private SignedJWT mint(String scenario) throws Exception {
        Map<String, Object> result = result(given()
                .contentType(ContentType.JSON)
                .body(Map.of("scenario", scenario))
                .post("oidc/api/foreign_token"));
        assertEquals(scenario, result.get("scenario"));
        return SignedJWT.parse((String) result.get("foreign_access_token"));
    }

    private Response introspect(String token, String user, String password) {
        return given()
                .auth().preemptive().basic(user, password)
                .contentType(ContentType.URLENC)
                .formParam("token", token)
                .post("oidc/api/mock-as/introspect");
    }

    private JWKSet jwkSet() throws Exception {
        return JWKSet.parse(given().get("oidc/api/mock-as/jwks").asString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> result(Response response) {
        assertEquals(200, response.statusCode());
        return (Map<String, Object>) response.as(mapTypeRef).get("result");
    }
}

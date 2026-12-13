package local.hwak.fleetworker;
import org.junit.Test;
import org.json.JSONObject;
import java.security.*;
import java.util.Base64;
import java.nio.charset.StandardCharsets;
import static org.junit.Assert.*;

public class RouteSyncTest {
    @Test public void preferPreviousButNeverRestoreWithdrawn() throws Exception {
        JSONObject slow=new JSONObject().put("url","http://slow.example:1234");
        JSONObject good=new JSONObject().put("url","socks5://good.example:4321");
        JSONObject gone=new JSONObject().put("url","http://gone.example:8888");
        org.json.JSONArray result=RouteSync.ordered(new org.json.JSONArray().put(slow).put(good),
                new org.json.JSONArray().put(gone).put(good));
        assertEquals(2,result.length());
        assertSame(good,result.get(0));
        assertSame(slow,result.get(1));
    }
    @Test public void signedEnvelopeBindsRecipientAndTime() throws Exception {
        KeyPairGenerator gen=KeyPairGenerator.getInstance("EC");
        gen.initialize(256);
        KeyPair pair=gen.generateKeyPair();
        String key=Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        String json="{\"version\":1,\"worker_id\":\"unit\",\"issued_ms\":100,\"expires_ms\":300,\"required_country\":\"RU\",\"targets\":[\"https://example.org/\"],\"verified\":[]}";
        Signature s=Signature.getInstance("SHA256withECDSA");
        s.initSign(pair.getPrivate());
        s.update(("fleet-routes-v1\n"+json).getBytes(StandardCharsets.UTF_8));
        JSONObject env=new JSONObject().put("payload",json).put("signature",Base64.getEncoder().encodeToString(s.sign()));
        String rev=Operations.hex(MessageDigest.getInstance("SHA-256").digest(json.getBytes(StandardCharsets.UTF_8)));
        assertNotNull(RouteSync.verify(env,"unit",rev,99,150,key));
        assertThrows(SecurityException.class,()->RouteSync.verify(env,"other",rev,99,150,key));
        assertThrows(SecurityException.class,()->RouteSync.verify(env,"unit",rev,100,150,key));
        assertThrows(SecurityException.class,()->RouteSync.verify(env,"unit",rev,99,300,key));
        assertThrows(SecurityException.class,()->RouteSync.verify(env.put("payload",json+" "),"unit",rev,99,150,key));
    }
}

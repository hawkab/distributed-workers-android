package local.hwak.fleetworker;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.provider.Settings;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.*;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;

/** Optional private egress policy. No LAN listener or management session. */
final class RouteSync {
    private static final String PUBLIC_KEY = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtPMkSlEMlAWhqPQsoKXqvsNI25+k6L19VVAKCPOcNEKcKT8PRmIfwGcKOZPI/c9TvZVDjGkON+jjrjPLT84Z/A==";
    private static final AtomicBoolean checking = new AtomicBoolean();
    private static final long HOUR = TimeUnit.HOURS.toMillis(1);
    private static String hash(String text) throws Exception {
        return Operations.hex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
    static JSONObject verify(JSONObject envelope, String worker, String revision,
                             long previous, long now, String key) throws Exception {
        String payload = envelope.getString("payload");
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(KeyFactory.getInstance("EC").generatePublic(
            new X509EncodedKeySpec(Base64.getDecoder().decode(key))));
        verifier.update(("fleet-routes-v1\n" + payload).getBytes(StandardCharsets.UTF_8));
        if (!verifier.verify(Base64.getDecoder().decode(envelope.getString("signature")))
                || !hash(payload).equals(revision)) throw new SecurityException("route_signature");
        JSONObject doc = new JSONObject(payload);
        long issued = doc.getLong("issued_ms");
        if (!worker.equals(doc.getString("worker_id")) || doc.getInt("version") != 1
                || issued <= previous || issued >= doc.getLong("expires_ms")
                || now >= doc.getLong("expires_ms") || !"RU".equals(doc.getString("required_country")))
            throw new SecurityException("route_identity_or_freshness");
        JSONArray targets = doc.getJSONArray("targets");
        if (targets.length()==0) throw new SecurityException("missing_targets");
        for (int i=0;i<targets.length();i++) ReleaseSource.publicHttps(targets.getString(i));
        JSONArray routes = doc.getJSONArray("verified");
        for (int i=0;i<routes.length();i++) {
            JSONObject route = routes.getJSONObject(i);
            new TaskProxies.Endpoint(route);
            java.time.Instant.parse(route.getString("verified_at"));
            if (!"RU".equals(route.getString("exit_country")) || route.getString("exit_ip").isEmpty())
                throw new SecurityException("route_country");
        }
        return doc;
    }

    static JSONArray ordered(JSONArray candidates,JSONArray successful) throws Exception {
        Set<String> preferred=new HashSet<>();
        if(successful!=null)for(int i=0;i<successful.length();i++)
            preferred.add(new TaskProxies.Endpoint(successful.getJSONObject(i)).hash);
        JSONArray result=new JSONArray();
        for(boolean first:new boolean[]{true,false}) for(int i=0;i<candidates.length();i++){
            JSONObject row=candidates.getJSONObject(i);
            if(preferred.contains(new TaskProxies.Endpoint(row).hash)==first)result.put(row);
        }
        return result;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("signed_routes", Context.MODE_PRIVATE);
    }
    // A network handle is scoped to the current boot. No SSID/location access.
    static String network(Context c) {
        Network n=c.getSystemService(ConnectivityManager.class).getActiveNetwork();
        return n==null ? "" : Settings.Global.getInt(c.getContentResolver(),Settings.Global.BOOT_COUNT,-1)+"-"+n.getNetworkHandle();
    }
    private static boolean owns(SharedPreferences p, Configuration cfg) {
        return cfg!=null && cfg.workerId.equals(p.getString("owner",null)) && cfg.baseUrl.equals(p.getString("origin",null));
    }
    private static JSONObject cached(SharedPreferences p,String net) throws Exception {
        return new JSONObject(p.getString("net."+net,"{}"));
    }
    static JSONObject receipt(Context c,Configuration cfg) throws Exception {
        SharedPreferences p=prefs(c);
        if (!owns(p,cfg)) return new JSONObject();
        String rev=p.getString("revision","");
        JSONObject cache=cached(p,network(c));
        return new JSONObject().put("revision",rev).put("applied",rev.equals(cache.optString("revision"))
                && cache.optLong("until")>System.currentTimeMillis())
                .put("eligible",cache.optInt("count"));
    }
    static TaskProxies active(Context c) throws Exception {
        SharedPreferences p=prefs(c);
        if (!p.contains("revision")) return null;
        String net=network(c);
        JSONObject cache=cached(p,net);
        String healthKey="health."+net;
        if (!owns(p,Configuration.load(c)) || net.isEmpty() || cache.optLong("until")<=System.currentTimeMillis())
            cache=new JSONObject();
        return new TaskProxies(new JSONObject().put("mode","required").put("required_country","RU"),
                cache,new JSONObject(p.getString(healthKey,"{}")),
                h->{ if(net.equals(network(c))) p.edit().putString(healthKey,h.toString()).apply(); });
    }

    static void networkAvailable(Context c) {
        try {
            Configuration cfg=Configuration.load(c);
            if(owns(prefs(c),cfg)) receive(c,cfg,new JSONObject().put("route_revision",prefs(c).getString("revision","")));
        }catch(Exception ignored){ /* next authenticated heartbeat will retry */ }
    }

    static void receive(Context c, Configuration cfg, JSONObject response) {
        if (response==null || !response.has("route_revision")) return;
        if(!response.has("route_policy")) try {
            JSONObject last=cached(prefs(c),network(c));
            if(response.optString("route_revision").equals(last.optString("revision"))
                    && System.currentTimeMillis()<last.optLong("retry")) return;
        }catch(Exception invalid){ /* rebuild this network's cache */ }
        if(!checking.compareAndSet(false,true))return;
        String startedOn=network(c);
        Thread task=new Thread(()->{
            try {
                if (!cfg.sameIdentity(Configuration.load(c))) return;
                String rev=response.getString("route_revision");
                SharedPreferences p=prefs(c);
                JSONObject doc;
                if (response.has("route_policy")) {
                    doc=verify(response.getJSONObject("route_policy"),cfg.workerId,rev,
                        owns(p,cfg)?p.getLong("issued",0):0,System.currentTimeMillis(),PUBLIC_KEY);
                    SharedPreferences.Editor edit=p.edit();
                    if(!owns(p,cfg)) edit.clear();
                    if(!edit.putString("owner",cfg.workerId).putString("origin",cfg.baseUrl)
                        .putLong("issued",doc.getLong("issued_ms")).putString("revision",rev)
                        .putString("document",doc.toString()).commit()) return;
                } else {
                    if(!owns(p,cfg) || !rev.equals(p.getString("revision",""))) return;
                    doc=new JSONObject(p.getString("document","{}"));
                }
                check(c,p,doc,rev);
            } catch (Exception e) {
                android.util.Log.w("FleetRoutes","Policy not applied: "+e.getClass().getSimpleName());
            } finally {
                checking.set(false);
                if (!startedOn.equals(network(c))) networkAvailable(c);
            }
        },"signed-route-check");
        task.setDaemon(true);
        task.start();
    }

    private static void check(Context c,SharedPreferences p,JSONObject doc,String rev) throws Exception {
        String net=network(c);
        long now=System.currentTimeMillis();
        if (net.isEmpty() || now>=doc.getLong("expires_ms")) return;
        JSONObject previous=cached(p,net);
        if(rev.equals(previous.optString("revision")) && now<previous.optLong("retry")) return;
        JSONArray preferred=previous.optJSONArray("verified");
        if(preferred==null)preferred=ProxyConfiguration.previous(c);
        JSONArray candidates=ordered(doc.getJSONArray("verified"),preferred), accepted=new JSONArray();
        JSONObject memo=previous.optJSONObject("checks");
        if(memo==null) memo=new JSONObject();
        JSONObject checks=new JSONObject();
        JSONArray targets=doc.getJSONArray("targets");
        String probeKey=hash(targets.toString()+doc.getString("trust_roots"));
        OkHttpClient client=probeClient(doc.getString("trust_roots"));
        long retry=now+HOUR;
        long progress=android.os.SystemClock.elapsedRealtime();
        for(int i=0;i<candidates.length();i++){
            if(!net.equals(network(c))) return;
            JSONObject route=candidates.getJSONObject(i);
            TaskProxies.Endpoint endpoint=new TaskProxies.Endpoint(route);
            String key=hash(endpoint.hash+route.getString("verified_at")+probeKey);
            JSONObject check=memo.optJSONObject(key);
            if(check==null || now>=check.optLong("retry")){
                int failures=check==null?0:check.optInt("failures");
                boolean good=probe(client,endpoint,targets,p);
                long delay=good?HOUR:Math.min(HOUR,60000L<<Math.min(6,failures));
                check=new JSONObject().put("good",good).put("retry",System.currentTimeMillis()+delay)
                        .put("failures",good?0:failures+1);
            }
            checks.put(key,check);
            retry=Math.min(retry,check.getLong("retry"));
            if(check.getBoolean("good")) {
                accepted.put(route);
                // Install the first tested route immediately. A partial batch is
                // retried on restart. Never wait for unrelated dead endpoints.
                if(accepted.length()==1 && (!rev.equals(previous.optString("revision")) || previous.optInt("count")==0)){
                    if(!net.equals(network(c)) || !rev.equals(p.getString("revision","")))return;
                    JSONObject first=new JSONObject().put("verified",accepted).put("checks",checks)
                        .put("revision",rev).put("count",1).put("until",doc.getLong("expires_ms")).put("retry",0);
                    if(p.edit().putString("net."+net,first.toString()).commit()){
                        android.util.Log.i("FleetRoutes","First usable route in ms="+(android.os.SystemClock.elapsedRealtime()-progress));
                        WorkerService.routesReady();
                    }
                }
            }
        }
        if(!net.equals(network(c)) || !rev.equals(p.getString("revision",""))) return;
        // When healthy, leave inactive candidates alone until the central
        // refresh. Only an exhausted cache needs independent recovery retries.
        if(accepted.length()>0)retry=System.currentTimeMillis()+HOUR;
        JSONObject cache=new JSONObject().put("verified",accepted).put("checks",checks)
                .put("revision",rev).put("count",accepted.length()).put("until",doc.getLong("expires_ms")).put("retry",retry);
        SharedPreferences.Editor edit=p.edit();
        for(String key:p.getAll().keySet()) if(key.startsWith("net.") && cached(p,key.substring(4)).optLong("until")<=now){
            edit.remove(key).remove("health."+key.substring(4));
        }
        if(edit.putString("net."+net,cache.toString()).commit()) {
            android.util.Log.i("FleetRoutes","Signed policy applied, usable="+accepted.length());
            if(!rev.equals(previous.optString("revision")) || previous.optInt("count")!=accepted.length())
                WorkerService.routesReady();
        }
    }

    private static OkHttpClient probeClient(String roots) throws Exception {
        OkHttpClient.Builder builder=new OkHttpClient.Builder().connectTimeout(15,TimeUnit.SECONDS)
                .readTimeout(30,TimeUnit.SECONDS).followRedirects(false).retryOnConnectionFailure(false);
        if (!roots.isEmpty()) {
            KeyStore store=KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null,null);
            TrustManagerFactory factory=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init((KeyStore)null);
            int i=0;
            for(java.security.cert.Certificate cert:((X509TrustManager)factory.getTrustManagers()[0]).getAcceptedIssuers())
                store.setCertificateEntry("default"+i++,cert);
            for(java.security.cert.Certificate cert:CertificateFactory.getInstance("X.509").generateCertificates(
                    new ByteArrayInputStream(roots.getBytes(StandardCharsets.UTF_8))))
                store.setCertificateEntry("operator"+i++,cert);
            factory.init(store);
            SSLContext tls=SSLContext.getInstance("TLS");
            tls.init(null,factory.getTrustManagers(),null);
            builder.sslSocketFactory(tls.getSocketFactory(),(X509TrustManager)factory.getTrustManagers()[0]);
        }
        return builder.build();
    }
    private static boolean probe(OkHttpClient base,TaskProxies.Endpoint endpoint,JSONArray targets,
                                 SharedPreferences p) throws Exception {
        OkHttpClient.Builder builder=base.newBuilder();
        endpoint.apply(builder);
        OkHttpClient client=builder.build();
        for(int i=0;i<targets.length();i++){
            String url=targets.getString(i),gate="pause."+hash(url);
            if(p.getLong(gate,0)>System.currentTimeMillis())continue;
            try(Response response=client.newCall(new Request.Builder().url(url).build()).execute()){
                if(response.code()==200)return true;
                if(response.code()==429 || response.code()==503){
                    long until=System.currentTimeMillis()+60000;
                    String after=response.header("Retry-After");
                    if(after!=null)try{
                        until=System.currentTimeMillis()+TimeUnit.SECONDS.toMillis(Long.parseLong(after));
                    }catch(NumberFormatException ignored){
                        try{until=java.time.ZonedDateTime.parse(after,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();}
                        catch(java.time.DateTimeException invalid){/* use default */}
                    }
                    p.edit().putLong(gate,until).apply();
                }
            }catch(java.net.ConnectException | java.net.NoRouteToHostException down) {
                // Both targets would use the exact same unreachable endpoint.
                return false;
            }catch(java.io.IOException unavailable){/* try the next signed target */}
        }
        return false;
    }
}

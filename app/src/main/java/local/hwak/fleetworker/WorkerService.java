package local.hwak.fleetworker;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import java.net.URLEncoder;
import java.time.Instant;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

public final class WorkerService extends Service {
    private static volatile WorkerService running;
    private final AtomicBoolean closed=new AtomicBoolean();
    private final java.util.concurrent.ConcurrentHashMap<Integer,Slot> slots=new java.util.concurrent.ConcurrentHashMap<>();
    private volatile int target;
    private final WorkerConnection connection = new WorkerConnection();
    private final ExecutionLanes lanes = new ExecutionLanes();
    private final Object modeEvents = new Object();
    private long modeRevision;
    private volatile long profileRevision;
    private volatile long lastConfirmedTraffic;
    private TvPlaybackMonitor playback;
    private Boolean lastPlugged;
    private final BroadcastReceiver powerEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String action = i.getAction();
            if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                boolean plugged = i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED,0) != 0
                        || !i.getBooleanExtra(android.os.BatteryManager.EXTRA_PRESENT,true);
                if (lastPlugged != null && lastPlugged == plugged) return;
                lastPlugged = plugged;
                modeChanged(!plugged);
                return;
            }
            modeChanged(Intent.ACTION_POWER_DISCONNECTED.equals(action) || (playback == null && Intent.ACTION_SCREEN_ON.equals(action))
                    || getSystemService(PowerManager.class).isPowerSaveMode());
        }
    };
    private android.os.PowerManager.OnThermalStatusChangedListener thermalListener;
    private volatile boolean updating;
    private volatile JSONObject execution=new JSONObject();
    private final Admission admission=new Admission();
    private final Object wake=new Object();
    private static final long PRESENCE_MS = 15_000;
    private static final long IDLE_PRESENCE_MS = 60_000;
    private final ExecutorService threads=Executors.newCachedThreadPool();
    private Store store;
    private final android.net.ConnectivityManager.NetworkCallback networks = new android.net.ConnectivityManager.NetworkCallback() {
        @Override public void onCapabilitiesChanged(android.net.Network network, android.net.NetworkCapabilities caps) {
            if(caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    && network.equals(getSystemService(android.net.ConnectivityManager.class).getActiveNetwork()))
                RouteSync.networkAvailable(getApplicationContext());
        }
    };
    static void routesReady(){
        WorkerService service=running;
        if(service==null)return;
        synchronized(service.modeEvents){service.profileRevision++;}
        Slot primary=service.slots.get(0);
        if(primary!=null)primary.notifyHeartbeat();
    }
    
    final class Job {
        final JSONObject payload;final AtomicBoolean cancelled=new AtomicBoolean();volatile boolean leaseLost;volatile String progress="{}";volatile long nextHeartbeat;volatile NetworkOperations network;
        Job(JSONObject p){payload=p;}
        void cancel(){cancelled.set(true);lanes.signal();NetworkOperations n=network;if(n!=null)n.cancel();}
    }
    static void start(Context c,boolean update) {
        if(update)Store.get(c).setState("update_requested","true");
        WorkerService existing=running;if(existing!=null){existing.signal();existing.modeChanged(false);return;}
        try {c.startForegroundService(new Intent(c,WorkerService.class));}
        catch(RuntimeException e){Store.get(c).setState("worker_state","start_required");Store.get(c).setState("last_error","foreground_start_restricted");}
    }
    static void cancelCurrent(){WorkerService s=running;if(s!=null){for(Slot slot:s.slots.values()){Job j=slot.active.get();if(j!=null)j.cancel();}}}
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public void onCreate() {
        super.onCreate();
        store = Store.get(this);
        notification();
        running = this;
        getSystemService(android.net.ConnectivityManager.class).registerDefaultNetworkCallback(networks);
        android.app.UiModeManager ui = getSystemService(android.app.UiModeManager.class);
        if (ui != null && ui.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) {
            playback = new TvPlaybackMonitor(this, this::modeChanged);
            playback.start();
        }
        IntentFilter filter = new IntentFilter(Intent.ACTION_POWER_CONNECTED);
        filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        registerReceiver(powerEvents, filter);
        if (Build.VERSION.SDK_INT >= 29) {
            thermalListener = status -> modeChanged(status >= PowerManager.THERMAL_STATUS_LIGHT);
            getSystemService(PowerManager.class).addThermalStatusListener(thermalListener);
        }
        for (int id : Store.existingSlots(this)) {
            if (id == 0 || Store.get(this,id).hasWork()) startSlot(id);
        }
        threads.execute(this::monitor);
    }
    static void mediaAccessChanged() {
        WorkerService service = running;
        if (service != null && service.playback != null) service.playback.refreshSessions();
    }
    private void modeChanged(boolean restrict) {
        synchronized (modeEvents) {
            if (restrict) {
                target = Math.min(1,target);
                lanes.setSingle(true);
            }
            modeRevision++;
            modeEvents.notifyAll();
        }
    }
    @Override public int onStartCommand(Intent intent,int flags,int id){notification();signal();return START_STICKY;}
    private void notification() {
        NotificationManager manager=getSystemService(NotificationManager.class);NotificationChannel channel=new NotificationChannel("fleet_worker","Fleet Worker",NotificationManager.IMPORTANCE_MIN);channel.setShowBadge(false);manager.createNotificationChannel(channel);
        Notification notification=new Notification.Builder(this,"fleet_worker").setSmallIcon(R.drawable.ic_worker).setContentTitle("Fleet Worker").setContentText("Фоновая обработка заданий").setOngoing(true).setCategory(Notification.CATEGORY_SERVICE).build();
        if(Build.VERSION.SDK_INT>=34)startForeground(1,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);else startForeground(1,notification);
    }
    private synchronized void startSlot(int id){if(slots.containsKey(id))return;Slot slot=new Slot(id);slots.put(id,slot);threads.execute(slot::workLoop);threads.execute(slot::heartbeatLoop);}
    private boolean anyWork(){for(Slot s:slots.values())if(s.claiming||s.active.get()!=null||s.store.hasWork())return true;return false;}
    private JSONObject advertised()throws Exception{JSONObject p=new JSONObject(execution.toString());if(updating)p.put("max_concurrent_jobs",0);return p;}
    private void monitor() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        while (!closed.get()) {
            try {
                long revision;
                synchronized (modeEvents) { revision = modeRevision; }
                int busy = 0;
                for (Slot slot : slots.values()) if (slot.active.get() != null) busy++;
                JSONObject sample = admission.sample(this, busy, playback);
                int capacity = sample.getInt("max_concurrent_jobs");
                String mode = sample.getString("mode");
                boolean changed;
                synchronized (modeEvents) {
                    if (modeRevision != revision) continue;
                    changed = capacity != target || capacity != execution.optInt("max_concurrent_jobs", -1)
                            || !mode.equals(execution.optString("mode"));
                    execution = sample;
                    target = capacity;
                    lanes.setSingle(capacity <= 1);
                    if (changed) profileRevision++;
                }
                if (changed) {
                    // High-frequency telemetry stays in the live gateway profile.
                    store.setState("execution_budget", sample.toString());
                    for (int i = 0; i < capacity; i++) startSlot(i);
                    signal();
                    Slot primary = slots.get(0);
                    if (primary != null) primary.notifyHeartbeat();
                }
                synchronized (modeEvents) {
                    if (revision == modeRevision && !closed.get())
                        modeEvents.wait(onBattery() ? IDLE_PRESENCE_MS : busy == 0 ? PRESENCE_MS : 5000);
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception error) {
                modeChanged(true);
                pauseQuiet(2000);
            }
        }
    }
    private boolean onBattery() {
        return "mobile_battery".equals(execution.optString("mode"));
    }
    static long presenceInterval(boolean battery, boolean busy, long now, long lastClaim) {
        // A successful long poll already refreshes presence on the server.
        boolean recentlyClaimed = lastClaim > 0 && now - lastClaim <= IDLE_PRESENCE_MS;
        // An active lease heartbeat also refreshes server-side device presence.
        return battery && (busy || recentlyClaimed) ? IDLE_PRESENCE_MS : PRESENCE_MS;
    }
    static long deferPresence(long now, long lastTraffic, long policyDue, boolean battery, boolean profileDue) {
        if (!battery || profileDue || lastTraffic <= 0 || lastTraffic > now) return now;
        return Math.max(now, Math.min(lastTraffic + IDLE_PRESENCE_MS, policyDue));
    }
    static long quietBatteryDelay(int emptyPolls, int acceptedSeconds, long elapsedMs) {
        // With a short-poll gateway, coalesce radio activity only after two full
        // unanswered waits. An active queue never enters standby between jobs.
        if (emptyPolls < 2 || acceptedSeconds <= 0 || acceptedSeconds >= 50) return 0;
        long wait = acceptedSeconds * 1000L;
        if (elapsedMs + 1000L < wait) return 0;
        return Math.min(wait, Math.max(0,IDLE_PRESENCE_MS-elapsedMs));
    }
    static String executionFailureCode(Exception error) {
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof NetworkOperations.SourceUnavailable) return "network_transport_unavailable";
            if ("effect_uncertain".equals(cause.getMessage())) return "effect_uncertain";
        }
        return "execution_" + error.getClass().getSimpleName();
    }

    private final class Slot{
        final int slotId;final Store store;final AtomicReference<Job> active=new AtomicReference<>();volatile boolean claiming;
        final Object heartbeatWake = new Object();

        Slot(int id){slotId=id;store=Store.get(WorkerService.this,id);}
    private void workLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        long backoff=1000;
        int emptyBatteryPolls=0;
        long emptyRevision=-1;
        while(!closed.get()) {
            try {
                synchronized (wake) {
                    if (slotId >= target && !store.hasWork()) {
                        while (!closed.get() && slotId >= target) wake.wait();
                        continue;
                    }
                }
                Configuration config=connectedConfiguration();if(config==null){store.setState("worker_state","unconfigured");pause(5000);continue;}
                Api api=api(config);
                if(api.flushEffect()){backoff=1000;continue;}
                if(flushCompletion(api)) {backoff=1000;continue;}
                JSONObject pending=store.current();if(pending!=null){runJob(api,config,pending);backoff=1000;continue;}
                if((updating&&slotId!=0)||slotId>=target||!admitted()){store.setState("worker_state","paused_resources");pause(5000);continue;}
                long now=System.currentTimeMillis(),last=parseLong(store.getState("last_update_check","0")),interval=parseLong(store.getState("update_poll_seconds","900"))*1000;
                if(slotId==0&&(store.getState("update_requested","false").equals("true") || now-last>=interval)) {
                    updating=true;if(anyWork()){pause(1000);continue;}
                    store.setState("update_requested","false");store.setState("last_update_check",Long.toString(now));
                    try {new Updater(WorkerService.this,store).check(config);}catch(Exception e){store.setState("update_state","check_failed");store.setState("last_error","update_check_failed");}
                    if(store.getState("update_state","").equals("committing")){pause(1000);continue;}
                    updating=false;signal();
                }
                if(UpdatePolicy.blocksClaims(store.getState("update_state",""))) {
                    try{new Updater(WorkerService.this,store).check(config);}catch(Exception e){store.setState("last_error","update_reconcile_failed");}
                    if(UpdatePolicy.blocksClaims(store.getState("update_state",""))){store.setState("worker_state","updating");pause(1000);continue;}
                }
                store.setState("worker_state","idle");
                long revision;
                synchronized(modeEvents) { revision=modeRevision; }
                if (revision!=emptyRevision) { emptyBatteryPolls=0; emptyRevision=revision; }
                long claimStarted=SystemClock.elapsedRealtime();
                boolean batteryClaim=onBattery() && slotId==0;
                if (batteryClaim) api.requestedWaitSeconds=50;
                JSONObject response;claiming=true;try{if(slotId>=target||(updating&&slotId!=0))continue;response=api.post("/v1/jobs/claim",new JSONObject().put("worker_id",config.workerId).put("capabilities",capabilities()).put("slot_id",slotId));}finally{claiming=false;}
                synchronized (modeEvents) {
                    // A long poll has the profile it started with. Re-advertise after
                    // its last server-side write if the device changed power meanwhile.
                    if (revision != modeRevision) {
                        profileRevision++;
                        slots.get(0).notifyHeartbeat();
                    }
                }
                lastConfirmedTraffic=SystemClock.elapsedRealtime();backoff=1000;
                if(response==null) {
                    if(api.appliedWaitSeconds==0) { emptyBatteryPolls=0; pause(5000); }
                    else if(batteryClaim && onBattery() && !getSystemService(PowerManager.class).isInteractive()) {
                        long elapsed=SystemClock.elapsedRealtime()-claimStarted;
                        emptyBatteryPolls=elapsed+1000L >= api.appliedWaitSeconds*1000L ? Math.min(2,emptyBatteryPolls+1) : 0;
                        long delay=quietBatteryDelay(emptyBatteryPolls,api.appliedWaitSeconds,elapsed);
                        synchronized(modeEvents) {
                            if(delay>0 && revision==modeRevision && !closed.get()) modeEvents.wait(delay);
                        }
                    } else emptyBatteryPolls=0;
                    continue;
                }
                emptyBatteryPolls=0;
                JSONObject job=response.getJSONObject("job");job.getString("id");job.getString("attempt_id");job.get("fencing_token");
                store.claimed(job);backoff=1000;
            } catch(InterruptedException e){Thread.currentThread().interrupt();return;}
            catch(Exception e){invalidateRejectedConnection(e);store.setState("last_error",connectionError(e,"worker_retry"));store.setState("worker_state","waiting_connection");pauseQuiet(backoff);backoff=Math.min(60000,backoff*2);}
        }
    }
    private Api api(Configuration configuration){return new Api(configuration,store,capabilities(),caps->WorkerProfile.collect(WorkerService.this,caps,advertised()));}
    private Configuration connectedConfiguration()throws Exception {
        return connection.ensure(new WorkerConnection.Persistence(){
            @Override public Configuration load(){return Configuration.load(WorkerService.this);}
            @Override public Configuration assign(Configuration expected,String workerId){return Configuration.acceptServerId(WorkerService.this,expected,workerId);}
            @Override public void policy(JSONObject response)throws Exception {if(response.has("update_poll_seconds")&&response.getLong("update_poll_seconds")>0)WorkerService.this.store.setState("update_poll_seconds",Long.toString(response.getLong("update_poll_seconds")));}
        },configured->api(configured).post("/v1/workers/connect",new JSONObject()));
    }
    private void invalidateRejectedConnection(Exception error){if(error instanceof Api.Failure&&(((Api.Failure)error).status==401||((Api.Failure)error).status==403))connection.invalidate();}
    private static String connectionError(Exception error,String fallback){
        if(error instanceof Api.Failure)return "api_http_"+((Api.Failure)error).status;
        String message=error.getMessage();
        for(String known:new String[]{"pending_work_identity","configuration_changed_during_connect","identity_write_failed","connect_profile_schema_invalid","server_worker_id_required","worker_not_connected"})if(known.equals(message))return known;
        return fallback;
    }
    private boolean flushCompletion(Api api)throws Exception {
        JSONObject completion=store.nextCompletion();if(completion==null)return false;
        String id=completion.getString("job_id"),attempt=completion.getString("attempt_id");JSONObject request=new JSONObject(completion.toString());request.remove("job_id");
        JSONObject ack=api.post("/v1/jobs/"+path(id)+"/complete",request);
        if(ack==null || !id.equals(ack.optString("job_id")) || !attempt.equals(ack.optString("attempt_id")) || !(ack.optBoolean("committed")||ack.optBoolean("candidate_saved")))throw new IllegalStateException("completion_not_acknowledged");
        store.acknowledged(id,attempt);store.setState("last_job_id",id);store.setState("last_job_status",completion.optString("status"));store.setState("last_error","");return true;
    }
    private void runJob(Api api,Configuration config,JSONObject payload)throws Exception {
        Job control=new Job(payload);lanes.enter(slotId);active.set(control);notifyHeartbeat();store.setState("worker_state","running");
        try {
            heartbeatJob(api,config,control);
            if(control.leaseLost){store.abandonCurrent(payload.getString("id"));return;}
            Object result;
            try {
                java.util.function.BooleanSupplier cancelled = control.cancelled::get;
                java.util.function.BooleanSupplier shouldStop = () -> lanes.cancelledOrAwait(slotId,cancelled);
                if (shouldStop.getAsBoolean()) throw new CancellationException();
                String operation = payload.getString("operation");
                if (!operation.equals("sha256") && !operation.equals("text.normalize"))
                    control.network = network(api, payload, control, shouldStop);
                result=Operations.execute(payload,store.checkpoint(payload.getString("id")),shouldStop,callbacks(payload.getString("id"),control),control.network);
            }catch(CancellationException e){
                if(closed.get())return;if(control.leaseLost){store.abandonCurrent(payload.getString("id"));return;}
                saveCompletion(config,payload,"failed",JSONObject.NULL,"cancelled");return;
            } catch (Exception e) {
                if (closed.get()) return;
                // Store the terminal attempt before releasing the slot. A control
                // outage retries this receipt without executing the task again.
                saveCompletion(config, payload, "failed", JSONObject.NULL, executionFailureCode(e));
                return;
            }
            catch(StackOverflowError e){if(closed.get())return;saveCompletion(config,payload,"failed",JSONObject.NULL,"script_stack_exhausted");return;}
            catch(OutOfMemoryError e){if(closed.get())return;saveCompletion(config,payload,"failed",JSONObject.NULL,"script_memory_exhausted");return;}
            if(!closed.get())saveCompletion(config,payload,"succeeded",result,null);
        }finally {lanes.leave(slotId);if(control.network!=null)control.network.close();active.compareAndSet(control,null);notifyHeartbeat();}
    }
    private Operations.Checkpoints callbacks(String id, Job control) {
        return new Operations.Checkpoints() {
            @Override public void checkpoint(String json) { store.checkpoint(id,json); control.progress=json; }
            @Override public void progress(String json) { control.progress=json; }
        };
    }
    private NetworkOperations network(Api api, JSONObject payload, Job control,
                                      java.util.function.BooleanSupplier stop) throws Exception {
        String id = payload.getString("id");
        Operations.Checkpoints callbacks = callbacks(id,control);
        return new NetworkOperations(api.networkGateway(payload,control.cancelled::get),stop,callbacks,
                payload.optJSONObject("network"), store.artifacts(id), ids->store.artifacts(id,ids),
                ProxyConfiguration.load(WorkerService.this));
    }
    private void saveCompletion(Configuration config,JSONObject payload,String status,Object result,String code)throws Exception {
        JSONObject completion=identity(config,payload).put("job_id",payload.getString("id")).put("status",status).put("result",result);
        Job control=active.get();if(control!=null)completion.put("artifact_ids",control.network==null ? new JSONArray() : control.network.artifactIds());
        if(code!=null)completion.put("error",new JSONObject().put("code",code).put("message",code));
        if(JsonResultStream.utf8Length(completion.toString())>Api.CONTROL_JSON_BYTES) {
            if(control==null)throw new IllegalStateException("artifact_host_unavailable");
            if(control.network==null) control.network=network(api(config),payload,control,
                    () -> lanes.cancelledOrAwait(slotId,control.cancelled::get));
            completion.put("result",control.network.resultArtifact(JsonResultStream.stringify(result),payload.getString("attempt_id")));
            completion.put("artifact_ids",control.network.artifactIds());
        }
        store.completion(payload,completion);store.setState("worker_state","uploading");
    }
    private void heartbeatLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        long nextPresence = 0, policyDue = 0, sentProfile = -1;
        long presenceRetry = 3000;
        long nextLeaseRetry = 0;
        Job previous = null;
        while (!closed.get()) {
            Job job = active.get();
            if (job != previous) { nextLeaseRetry = 0; previous = job; }
            long now = SystemClock.elapsedRealtime();
            boolean renew = job != null && !job.cancelled.get() && !job.leaseLost
                    && now >= Math.max(job.nextHeartbeat, nextLeaseRetry);
            long revision = profileRevision;
            boolean presence = slotId == 0 && (sentProfile != revision || now >= nextPresence);
            if (presence) {
                long deferred = deferPresence(now,lastConfirmedTraffic,policyDue,onBattery(),sentProfile != revision);
                if (deferred > now) { nextPresence = deferred; presence = false; }
            }
            if (presence) sentProfile = revision; // Failures use the same bounded reconnect backoff.
            if (renew || presence) {
                try {
                    Configuration config = connectedConfiguration();
                    if (config == null) throw new IllegalStateException("worker_not_connected");
                    Api api = api(config);
                    // Renew an active lease first, even if a device presence update just failed.
                    if (renew) heartbeatJob(api, config, job);
                    if (presence) {
                        sendPresence(api, config);
                        now = SystemClock.elapsedRealtime();
                        nextPresence = now + presenceInterval(onBattery(), job != null, now, lastConfirmedTraffic);
                        policyDue = now + 1000L * parseLong(store.getState("update_poll_seconds","900"));
                        presenceRetry = 3000;
                    }
                } catch (Exception error) {
                    invalidateRejectedConnection(error);
                    store.setState("last_error", connectionError(error, "heartbeat_unavailable"));
                    now = SystemClock.elapsedRealtime();
                    if (renew) nextLeaseRetry = now + 3000;
                    if (presence) {
                        policyDue = 0;
                        nextPresence = now + presenceRetry;
                        if (job == null) presenceRetry = Math.min(IDLE_PRESENCE_MS, presenceRetry * 2);
                    }
                }
            }
            long due = slotId == 0 ? nextPresence : Long.MAX_VALUE;
            if (job != null && !job.cancelled.get() && !job.leaseLost)
                due = Math.min(due, Math.max(job.nextHeartbeat, nextLeaseRetry));
            // An unused secondary slot sleeps until it owns a job. Checking the identity
            // under the same lock as notification also covers arrival just before wait().
            synchronized (heartbeatWake) {
                if (closed.get() || active.get() != job || (slotId == 0 && profileRevision != revision)) continue;
                try {
                    if (due == Long.MAX_VALUE) heartbeatWake.wait();
                    else {
                        long delay = due - SystemClock.elapsedRealtime();
                        if (delay > 0) heartbeatWake.wait(delay);
                    }
                } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return; }
            }
        }
    }
    private void notifyHeartbeat() {
        synchronized (heartbeatWake) { heartbeatWake.notifyAll(); }
    }
    private void sendPresence(Api api, Configuration config) throws Exception {
        JSONObject body = new JSONObject().put("worker_id", config.workerId)
                .put("version_code", BuildConfig.VERSION_CODE).put("version_name", BuildConfig.VERSION_NAME)
                .put("capabilities", capabilities()).put("abis", new JSONArray(Build.SUPPORTED_ABIS))
                .put("state", store.getState("worker_state", "starting"));
        for (Slot slot : slots.values()) {
            Job current = slot.active.get();
            if (current != null) {
                body.put("active_job_id", current.payload.optString("id")).put("state", "executing");
                break;
            }
        }
        body.put("route_sync",RouteSync.receipt(WorkerService.this,config));
        JSONObject policy = api.post("/v1/workers/heartbeat", body);
        RouteSync.receive(getApplicationContext(),config,policy);
        if (policy != null && policy.optLong("update_poll_seconds") > 0)
            store.setState("update_poll_seconds", Long.toString(policy.getLong("update_poll_seconds")));
        store.setState("last_heartbeat_at", Long.toString(System.currentTimeMillis()));
    }
    private void heartbeatJob(Api api,Configuration config,Job job)throws Exception {
        synchronized(job) {
            if(job.leaseLost || active.get()!=job || SystemClock.elapsedRealtime()<job.nextHeartbeat)return;
            JSONObject progress=new JSONObject().put("state","executing");Object value=new JSONTokener(job.progress).nextValue();progress.put("value",value);
            String checkpoint=store.checkpoint(job.payload.getString("id"));if(!checkpoint.equals("null"))progress.put("checkpoint",new JSONTokener(checkpoint).nextValue());
            try {
                JSONObject response=api.post("/v1/jobs/"+path(job.payload.getString("id"))+"/heartbeat",identity(config,job.payload).put("progress",progress));
                long delay=15000;
                    if(response!=null){if(response.optBoolean("cancel_requested"))job.cancel();String until=response.optString("lease_until","");if(!until.isEmpty()){try{long remaining=Instant.parse(until).toEpochMilli()-System.currentTimeMillis();if(remaining>0)delay=Math.max(1000,Math.min(15000,remaining/3));}catch(Exception ignored){}}}
                lastConfirmedTraffic=SystemClock.elapsedRealtime();
                job.nextHeartbeat=lastConfirmedTraffic+delay;
            }catch(Api.Failure e){if(e.status==404 || e.status==409){job.leaseLost=true;job.cancel();store.setState("last_error","lease_lost");return;}throw e;}
        }
    }
    private static JSONObject identity(Configuration c,JSONObject p)throws Exception{return new JSONObject().put("worker_id",c.workerId).put("attempt_id",p.getString("attempt_id")).put("fencing_token",p.get("fencing_token"));}
    private boolean admitted() {
        ActivityManager.MemoryInfo memory=new ActivityManager.MemoryInfo();getSystemService(ActivityManager.class).getMemoryInfo(memory);
        if(memory.lowMemory || memory.availMem<=memory.threshold)return false;
        return Build.VERSION.SDK_INT<29 || getSystemService(PowerManager.class).getCurrentThermalStatus()<PowerManager.THERMAL_STATUS_SEVERE;
    }
    }
    static JSONArray capabilities(){return new JSONArray().put("sha256").put("text.normalize").put("javascript").put("javascript.portable.v1").put("http.request").put("artifact.stream").put("proxy.egress.v1");}
    private static String path(String id)throws Exception{return URLEncoder.encode(id,"UTF-8");}
    private static long parseLong(String s){try{return Long.parseLong(s);}catch(NumberFormatException e){return 0;}}
    private void signal(){synchronized(wake){wake.notifyAll();}}
    private void pause(long millis)throws InterruptedException {synchronized(wake){wake.wait(millis);}}
    private void pauseQuiet(long millis){try{pause(millis);}catch(InterruptedException e){Thread.currentThread().interrupt();}}
    @Override public void onDestroy(){closed.set(true);unregisterReceiver(powerEvents);
        getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(networks);
        if (playback != null) playback.close();
        if (Build.VERSION.SDK_INT >= 29 && thermalListener != null)
            getSystemService(PowerManager.class).removeThermalStatusListener(thermalListener);
        modeChanged(true);for(Slot slot:slots.values()){Job job=slot.active.get();if(job!=null)job.cancel();}signal();threads.shutdownNow();running=null;super.onDestroy();}
}

package local.hwak.fleetworker;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONObject;
import org.json.JSONArray;

final class Store extends SQLiteOpenHelper {
    private static final java.util.Map<Integer,Store> instances=new java.util.HashMap<>();
    static synchronized Store get(Context c) { return get(c,0); }
    static synchronized Store get(Context c,int slot) { return instances.computeIfAbsent(slot,k->new Store(c.getApplicationContext(),k)); }
    static java.util.Set<Integer> existingSlots(Context c) {
        java.util.Set<Integer> ids = new java.util.TreeSet<>();
        ids.add(0);
        for (String file : c.databaseList()) {
            if (!file.startsWith("worker-slot-") || !file.endsWith(".db")) continue;
            try {
                int id = Integer.parseInt(file.substring("worker-slot-".length(), file.length()-3));
                if (id > 0 && file.equals("worker-slot-"+id+".db")) ids.add(id);
            } catch (NumberFormatException ignored) { }
        }
        return ids;
    }
    static synchronized boolean hasAnyWork(Context c) {
        for (int id : existingSlots(c)) if (get(c,id).hasWork()) return true;
        return false;
    }
    static JSONObject serviceStatus(Context c) throws org.json.JSONException {
        JSONObject base = get(c).status();
        int jobs = base.has("active_job_id") ? 1 : 0;
        for (int id : existingSlots(c)) {
            if (id == 0) continue;
            JSONObject extra = get(c,id).status();
            for (String k : new String[]{"outbox","effect_outbox","effect_delivery_rejected"})
                base.put(k,base.optInt(k)+extra.optInt(k));
            if (extra.has("active_job_id")) {
                jobs++;
                if (!base.has("active_job_id")) base.put("active_job_id",extra.get("active_job_id"));
            }
        }
        base.put("parallel_jobs", Integer.toString(jobs));
        return base;
    }
    private Store(Context c,int slot) { super(c, slot==0?"worker.db":"worker-slot-"+slot+".db", null, 1); setWriteAheadLoggingEnabled(true); }
    @Override public void onConfigure(SQLiteDatabase db) { db.execSQL("PRAGMA synchronous=FULL"); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE current_job(singleton INTEGER PRIMARY KEY CHECK(singleton=1),payload TEXT NOT NULL)");
        db.execSQL("CREATE TABLE outbox(job_id TEXT NOT NULL,attempt_id TEXT NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(job_id,attempt_id))");
        db.execSQL("CREATE TABLE checkpoints(job_id TEXT PRIMARY KEY,payload TEXT NOT NULL)");
        db.execSQL("CREATE TABLE state(name TEXT PRIMARY KEY,value TEXT NOT NULL)");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion) { throw new IllegalStateException("unsupported_schema"); }
    synchronized void claimed(JSONObject job) {
        ContentValues v = new ContentValues(); v.put("singleton",1); v.put("payload",job.toString());
        if(getWritableDatabase().insertWithOnConflict("current_job",null,v,SQLiteDatabase.CONFLICT_REPLACE)==-1) throw new IllegalStateException("claim_write_failed");
    }
    synchronized JSONObject current() { return queryJson("SELECT payload FROM current_job WHERE singleton=1",null); }
    synchronized JSONObject nextCompletion() { return queryJson("SELECT payload FROM outbox ORDER BY rowid LIMIT 1",null); }
    synchronized boolean hasWork() {
        String sql = "SELECT EXISTS(SELECT 1 FROM current_job) OR EXISTS(SELECT 1 FROM outbox)"
                + " OR EXISTS(SELECT 1 FROM state WHERE name GLOB 'effect_finish:*')";
        try (Cursor cursor = getReadableDatabase().rawQuery(sql, null)) {
            return cursor.moveToFirst() && cursor.getInt(0) != 0;
        }
    }
    synchronized JSONObject nextEffect() { return queryJson("SELECT value FROM state WHERE name GLOB 'effect_finish:*' ORDER BY rowid LIMIT 1",null); }
    EffectOutbox.Persistence effectPersistence(){return new EffectOutbox.Persistence(){
        public void put(String key,JSONObject record){setState("effect_finish:"+key,record.toString());}
        public JSONObject next(){return nextEffect();}
        public void acknowledge(String key){synchronized(Store.this){getWritableDatabase().delete("state","name=?",new String[]{"effect_finish:"+key});}}
        public void quarantine(JSONObject record,String reason){synchronized(Store.this){
            SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
            try{String key=record.getString("key");record.put("rejection",reason);setState("effect_rejected:"+key,record.toString());db.delete("state","name=?",new String[]{"effect_finish:"+key});db.setTransactionSuccessful();}
            catch(org.json.JSONException e){throw new IllegalStateException("invalid_effect_record",e);}finally{db.endTransaction();}
        }}
    };}
    synchronized void completion(JSONObject job, JSONObject completion) {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            ContentValues v=new ContentValues();v.put("job_id",job.optString("id"));v.put("attempt_id",job.optString("attempt_id"));v.put("payload",completion.toString());
            if(db.insertWithOnConflict("outbox",null,v,SQLiteDatabase.CONFLICT_REPLACE)==-1) throw new IllegalStateException("outbox_write_failed");
            db.delete("current_job","singleton=1",null);db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    synchronized void acknowledged(String id,String attempt) {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {db.delete("outbox","job_id=? AND attempt_id=?",new String[]{id,attempt});db.delete("checkpoints","job_id=?",new String[]{id});db.delete("state","name=?",new String[]{"job_artifacts:"+id});db.setTransactionSuccessful();}
        finally {db.endTransaction();}
    }
    synchronized void abandonCurrent(String id) { getWritableDatabase().delete("current_job","singleton=1",null); setState("last_stale_job",id); }
    synchronized JSONArray artifacts(String id){try{return new JSONArray(getState("job_artifacts:"+id,"[]"));}catch(org.json.JSONException e){throw new IllegalStateException("stored_artifacts_invalid",e);}}
    synchronized void artifacts(String id,JSONArray ids){setState("job_artifacts:"+id,ids.toString());}
    synchronized void checkpoint(String id,String value) {
        ContentValues v=new ContentValues();v.put("job_id",id);v.put("payload",value);
        if(getWritableDatabase().insertWithOnConflict("checkpoints",null,v,SQLiteDatabase.CONFLICT_REPLACE)==-1) throw new IllegalStateException("checkpoint_write_failed");
    }
    synchronized String checkpoint(String id) {
        try(Cursor c=getReadableDatabase().rawQuery("SELECT payload FROM checkpoints WHERE job_id=?",new String[]{id})){return c.moveToFirst()?c.getString(0):"null";}
    }
    // These scalar UI/policy values can be reported repeatedly during one idle period.
    // Durable job state and outbox writes still follow their original transactions.
    private final java.util.Map<String,String> stableState = new java.util.HashMap<>();
    synchronized void setState(String name,String value) {
        boolean stable = name.equals("worker_state") || name.equals("last_error") || name.equals("update_poll_seconds");
        if (stable && value.equals(stableState.get(name))) return;
        ContentValues v=new ContentValues();v.put("name",name);v.put("value",value);
        if(getWritableDatabase().insertWithOnConflict("state",null,v,SQLiteDatabase.CONFLICT_REPLACE)==-1) throw new IllegalStateException("state_write_failed");
        if (stable) stableState.put(name, value);
    }
    synchronized String getState(String name,String fallback) {
        try(Cursor c=getReadableDatabase().rawQuery("SELECT value FROM state WHERE name=?",new String[]{name})){return c.moveToFirst()?c.getString(0):fallback;}
    }
    synchronized JSONObject status() {
        JSONObject o=new JSONObject();
        try {
            o.put("version_code",BuildConfig.VERSION_CODE).put("version_name",BuildConfig.VERSION_NAME);
            JSONObject j=current();if(j!=null)o.put("active_job_id",j.optString("id"));
            try(Cursor c=getReadableDatabase().rawQuery("SELECT count(*) FROM outbox",null)){if(c.moveToFirst())o.put("outbox",c.getInt(0));}
            try(Cursor c=getReadableDatabase().rawQuery("SELECT count(*) FROM state WHERE name GLOB 'effect_finish:*'",null)){if(c.moveToFirst())o.put("effect_outbox",c.getInt(0));}
            try(Cursor c=getReadableDatabase().rawQuery("SELECT count(*) FROM state WHERE name GLOB 'effect_rejected:*'",null)){if(c.moveToFirst())o.put("effect_delivery_rejected",c.getInt(0));}
            for(String key:new String[]{"worker_state","last_error","last_job_id","last_job_status","update_state","update_version","update_session","update_source","update_source_state","update_poll_seconds","last_update_check","last_heartbeat_at","execution_budget","parallel_jobs"})o.put(key,getState(key,""));
        }catch(Exception ignored){ }
        return o;
    }
    private JSONObject queryJson(String sql,String[] args) {
        try(Cursor c=getReadableDatabase().rawQuery(sql,args)){return c.moveToFirst()?new JSONObject(c.getString(0)):null;}catch(org.json.JSONException e){throw new IllegalStateException("stored_json_invalid",e);}
    }
}

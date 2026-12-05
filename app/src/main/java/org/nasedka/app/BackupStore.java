package org.nasedka.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/** Portable backup schema, validation and population. Live I/O belongs to RestoreBackupService. */
public final class BackupStore {
    private BackupStore() {}
    public static final String FORMAT="nasedka-offline-full";
    public static final int VERSION=1;
    public static final String[] INCUBATION={
            "batches","entries","done"};
    public static final String[] FARM={
            "flock","flock_moves","feeds","feed_moves","finances","nests",
            "nest_notes","egg_harvest","farm_tasks","incubator_transfers","flock_notes"};
    private static JSONArray data(SQLiteDatabase db,String table) throws Exception {
        JSONArray rows=new JSONArray();
        try(Cursor c=db.rawQuery("SELECT * FROM "+table,null)){
            String[] columns=c.getColumnNames();
            while(c.moveToNext()){
                JSONObject row=new JSONObject();
                for(int i=0;i<columns.length;i++){
                    switch(c.getType(i)){
                        case Cursor.FIELD_TYPE_NULL:row.put(columns[i],JSONObject.NULL);break;
                        case Cursor.FIELD_TYPE_INTEGER:row.put(columns[i],c.getLong(i));break;
                        case Cursor.FIELD_TYPE_FLOAT:row.put(columns[i],c.getDouble(i));break;
                        case Cursor.FIELD_TYPE_STRING:row.put(columns[i],c.getString(i));break;
                        default:throw new IllegalStateException("Неподдерживаемый тип записи.");
                    }
                }
                rows.put(row);
            }
        }
        return rows;
    }
    static JSONObject all(SQLiteDatabase db,String[] tables) throws Exception {
        JSONObject out=new JSONObject();
        for(String table:tables)out.put(table,data(db,table));
        return out;
    }
    private static String string(JSONObject o,String key,int max) throws Exception {
        Object value=o.get(key);
        if(!(value instanceof String)||((String)value).length()>max)
            throw new IllegalArgumentException("Некорректное поле "+key);
        return (String)value;
    }
    private static long integer(JSONObject o,String key) throws Exception {
        Object value=o.get(key);
        if(!(value instanceof Integer)&&!(value instanceof Long))
            throw new IllegalArgumentException("Некорректное целое поле "+key);
        return ((Number)value).longValue();
    }
    static void validate(JSONObject root) throws Exception {
        long farmVersion=integer(root,"farm_version");
        if(!FORMAT.equals(root.opt("format"))||integer(root,"version")!=VERSION
                ||integer(root,"incuba_version")!=2
                ||(farmVersion!=1&&farmVersion!=2))
            throw new IllegalArgumentException("Неподдерживаемая версия резервной копии.");
        JSONObject inc=root.getJSONObject("incubation"),farm=root.getJSONObject("farm");
        for(String t:INCUBATION)if(inc.getJSONArray(t).length()>100000)
            throw new IllegalArgumentException("Слишком много записей в "+t);
        // Only the historical farm v1 format may omit flock_notes. A present
        // null/non-array is invalid even in v1, and v2 must include the table.
        if(farmVersion==1 && !farm.has("flock_notes"))
            farm.put("flock_notes",new JSONArray());
        for(String t:FARM)if(farm.getJSONArray(t).length()>100000)
            throw new IllegalArgumentException("Слишком много записей в "+t);
        // Normalize only the documented legacy column before strict row import.
        if(farmVersion==1) {
            JSONArray flocks=farm.getJSONArray("flock");
            for(int i=0;i<flocks.length();i++) {
                JSONObject row=flocks.getJSONObject(i);
                if(!row.has("hatched_at"))row.put("hatched_at",0);
            }
        }
        JSONObject prefs=root.getJSONObject("settings");
        Prefs.times(string(prefs,"checks",100));Prefs.times(string(prefs,"turns",100));
        Prefs.times(string(prefs,"sprays",100));
        if(!prefs.has("nest_checks"))prefs.put("nest_checks","09:00");
        Prefs.times(string(prefs,"nest_checks",100));
        if(!prefs.has("notifications") || !(prefs.get("notifications") instanceof Boolean))
            throw new IllegalArgumentException("Неверные настройки уведомлений.");
    }
    private static final class Column {
        final String type;
        final boolean required;
        Column(String type,boolean required) {this.type=type;this.required=required;}
    }
    private static Map<String,Column> columns(SQLiteDatabase db,String table) {
        Map<String,Column> out=new HashMap<>();
        try(Cursor c=db.rawQuery("PRAGMA table_info("+table+")",null)){
            while(c.moveToNext())
                out.put(c.getString(1),new Column(c.getString(2).toUpperCase(java.util.Locale.ROOT),
                        c.getInt(3)!=0||c.getInt(5)!=0));
        }
        return out;
    }
    private static void importTable(SQLiteDatabase db,String table,JSONArray rows) throws Exception {
        Map<String,Column> types=columns(db,table);
        if(types.isEmpty())throw new IllegalArgumentException("Неизвестная таблица "+table);
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.getJSONObject(i);
            // A complete backup stores every column, including explicit NULL.
            // Missing/defaulted IDs and fields must not mutate restored facts.
            for(String k:types.keySet())if(!row.has(k))
                throw new IllegalArgumentException("Нет поля "+table+"."+k);
            ContentValues values=new ContentValues();
            Iterator<String> keys=row.keys();
            while(keys.hasNext()){
                String k=keys.next();
                Column column=types.get(k);
                if(column==null)throw new IllegalArgumentException("Лишнее поле "+table+"."+k);
                String type=column.type;
                Object val=row.get(k);
                if(val==JSONObject.NULL) {
                    if(column.required)throw new IllegalArgumentException("Пустое обязательное поле "+table+"."+k);
                    values.putNull(k);
                }
                else if(type.contains("INT")){
                    values.put(k,integer(row,k));
                }else if(type.contains("REAL")||type.contains("FLOA")||type.contains("DOUB")){
                    if(!(val instanceof Number)||!Double.isFinite(((Number)val).doubleValue()))
                        throw new IllegalArgumentException("Неправильное число "+k);
                    values.put(k,((Number)val).doubleValue());
                }else {
                    if(!(val instanceof String)||((String)val).length()>2000)
                        throw new IllegalArgumentException("Неправильный текст "+k);
                    values.put(k,(String)val);
                }
            }
            db.insertOrThrow(table,null,values);
        }
    }
    static void populate(SQLiteDatabase db,JSONObject data,String[] tables,int version)
            throws Exception {
        db.beginTransaction();
        try {
            for(String t:tables) {
                // validate() normalizes the one permitted legacy omission.
                // Never silently invent a missing table during staging.
                importTable(db,t,data.getJSONArray(t));
            }
            db.setVersion(version);db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        try(Cursor c=db.rawQuery("PRAGMA integrity_check",null)){
            if(!c.moveToFirst()||!"ok".equalsIgnoreCase(c.getString(0)))
                throw new IllegalStateException("Нарушена целостность базы резервной копии.");
        }
    }
    private static long count(SQLiteDatabase db,String query) {
        try(Cursor c=db.rawQuery(query,null)){c.moveToFirst();return c.getLong(0);}
    }
    static void relations(SQLiteDatabase inc,SQLiteDatabase farm) {
        String[] checks={
            "SELECT COUNT(*) FROM entries WHERE batch_id NOT IN (SELECT id FROM batches)",
            "SELECT COUNT(*) FROM done WHERE batch_id NOT IN (SELECT id FROM batches)"};
        for(String query:checks)if(count(inc,query)>0)
            throw new IllegalArgumentException("В резервной копии повреждены связи инкубации.");
        String[] other={
            "SELECT COUNT(*) FROM flock_moves WHERE flock_id NOT IN (SELECT id FROM flock)",
            "SELECT COUNT(*) FROM flock_notes WHERE flock_id NOT IN (SELECT id FROM flock)",
            "SELECT COUNT(*) FROM feed_moves WHERE feed_id NOT IN (SELECT id FROM feeds)",
            "SELECT COUNT(*) FROM nest_notes WHERE nest_id NOT IN (SELECT id FROM nests)",
            "SELECT COUNT(*) FROM egg_harvest WHERE flock_id NOT IN (SELECT id FROM flock)",
            "SELECT COUNT(*) FROM incubator_transfers WHERE flock_id NOT IN (SELECT id FROM flock) OR quantity<=0",
            "SELECT COUNT(*) FROM finances WHERE feed_move_id IS NOT NULL AND feed_move_id NOT IN (SELECT id FROM feed_moves)",
            "SELECT COUNT(*) FROM flock_moves WHERE delta=0",
            "SELECT COUNT(*) FROM feeds WHERE name=''",
            "SELECT COUNT(*) FROM nests WHERE eggs<=0 OR hatched<0 OR hatched>eggs",
            "SELECT COUNT(*) FROM finances WHERE cents<=0",
            "SELECT COUNT(*) FROM flock WHERE id IN (SELECT flock_id FROM flock_moves GROUP BY flock_id HAVING SUM(delta)<0)",
            "SELECT COUNT(*) FROM feeds WHERE id IN (SELECT feed_id FROM feed_moves GROUP BY feed_id HAVING SUM(quantity)<-0.000001)"};
        for(String query:other)if(count(farm,query)>0)
            throw new IllegalArgumentException("В резервной копии повреждены связи учёта хозяйства.");
        try(Cursor c=farm.rawQuery("SELECT batch_id FROM incubator_transfers",null)){
            while(c.moveToNext()){
                try(Cursor b=inc.rawQuery("SELECT 1 FROM batches WHERE id=?",
                        new String[]{Long.toString(c.getLong(0))})){
                    if(!b.moveToFirst())
                        throw new IllegalArgumentException("Неверная связь вывода с поголовьем.");
                }
            }
        }
    }
}

package android.database.sqlite;

import android.content.Context;

/** JVM 宿主的最小 SQLiteOpenHelper 桩。 */
public abstract class SQLiteOpenHelper {
    public SQLiteOpenHelper(Context context, String name, SQLiteDatabase.CursorFactory factory, int version) {
    }

    public abstract void onCreate(SQLiteDatabase db);

    public abstract void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion);

    public SQLiteDatabase getWritableDatabase() {
        return new SQLiteDatabase();
    }

    public SQLiteDatabase getReadableDatabase() {
        return new SQLiteDatabase();
    }

    public void close() {
    }
}

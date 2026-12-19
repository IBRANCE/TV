package android.database.sqlite;

import android.database.Cursor;

/**
 * JVM 宿主的最小 SQLiteDatabase 桩。
 *
 * <p>Guard 载荷里常见的本地缓存/配置库会引用它。桩返回空游标、不落盘：
 * 加密源的业务数据都来自网络，本地库只是壳的辅助设施。
 */
public class SQLiteDatabase extends SQLiteClosable {
    public interface CursorFactory {
        Cursor newCursor(SQLiteDatabase db, Object cursorPointer);
    }

    public static SQLiteDatabase openDatabase(String path, CursorFactory factory, int flags) {
        return new SQLiteDatabase();
    }

    public static SQLiteDatabase openOrCreateDatabase(String path, CursorFactory factory) {
        return new SQLiteDatabase();
    }

    public static SQLiteDatabase openOrCreateDatabase(String path, CursorFactory factory, Object hook) {
        return new SQLiteDatabase();
    }

    public void execSQL(String sql) {
    }

    public void execSQL(String sql, Object[] bindArgs) {
    }

    public Cursor rawQuery(String sql, String[] selectionArgs) {
        return rawQuery(sql, selectionArgs, null);
    }

    public Cursor rawQuery(String sql, String[] selectionArgs, Object cancellationSignal) {
        return EmptyCursor.INSTANCE;
    }

    public long insert(String table, String nullColumnHack, Object values) {
        return 0;
    }

    public int update(String table, Object values, String whereClause, String[] whereArgs) {
        return 0;
    }

    public int delete(String table, String whereClause, String[] whereArgs) {
        return 0;
    }

    public void beginTransaction() {
    }

    public void setTransactionSuccessful() {
    }

    public void endTransaction() {
    }

    public int getVersion() {
        return 1;
    }

    public void setVersion(int version) {
    }

    public boolean isOpen() {
        return true;
    }
}

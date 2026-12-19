package android.database.sqlite;

import android.database.Cursor;

/** 空游标：本地缓存库在 JVM 上没有真实数据，返回空结果比 null 安全。 */
public final class EmptyCursor implements Cursor {
    public static final EmptyCursor INSTANCE = new EmptyCursor();

    private EmptyCursor() {
    }

    public int getCount() { return 0; }
    public boolean moveToFirst() { return false; }
    public boolean moveToNext() { return false; }
    public boolean moveToPosition(int position) { return false; }
    public boolean isAfterLast() { return true; }
    public boolean isBeforeFirst() { return true; }
    public int getColumnIndex(String name) { return -1; }
    public int getColumnIndexOrThrow(String name) { return -1; }
    public String getString(int columnIndex) { return null; }
    public int getInt(int columnIndex) { return 0; }
    public long getLong(int columnIndex) { return 0; }
    public short getShort(int columnIndex) { return 0; }
    public double getDouble(int columnIndex) { return 0; }
    public float getFloat(int columnIndex) { return 0; }
    public byte[] getBlob(int columnIndex) { return null; }
    public boolean isNull(int columnIndex) { return true; }
    public void close() { }
}

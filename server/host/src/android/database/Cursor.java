package android.database;

/** JVM 宿主的最小 Cursor 桩：只需要能过类加载与常见取值调用。 */
public interface Cursor {
    int getCount();
    boolean moveToFirst();
    boolean moveToNext();
    boolean moveToPosition(int position);
    boolean isAfterLast();
    boolean isBeforeFirst();
    int getColumnIndex(String name);
    int getColumnIndexOrThrow(String name);
    String getString(int columnIndex);
    int getInt(int columnIndex);
    long getLong(int columnIndex);
    short getShort(int columnIndex);
    double getDouble(int columnIndex);
    float getFloat(int columnIndex);
    byte[] getBlob(int columnIndex);
    boolean isNull(int columnIndex);
    void close();
}

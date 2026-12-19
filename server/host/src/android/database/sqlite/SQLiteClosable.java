package android.database.sqlite;

/** JVM 宿主的最小 SQLiteClosable 桩。 */
public abstract class SQLiteClosable implements AutoCloseable {
    public void acquireReference() {
    }

    public void releaseReference() {
    }

    protected void onAllReferencesReleased() {
    }

    @Override
    public void close() {
    }
}

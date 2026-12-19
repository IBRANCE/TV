package android.content.res;

public class TypedArray implements AutoCloseable {
  public String getString(int index) { return null; }
  public int getInt(int index, int def) { return def; }
  public boolean getBoolean(int index, boolean def) { return def; }
  public int getColor(int index, int def) { return def; }
  public int getResourceId(int index, int def) { return def; }
  public void recycle() {}
  @Override public void close() {}
}

package android.os;

import java.util.HashMap;
import java.util.Map;

public class BaseBundle {
  protected final Map<String, Object> map = new HashMap<>();
  public boolean containsKey(String key) { return map.containsKey(key); }
  public Object get(String key) { return map.get(key); }
  public void putString(String key, String value) { map.put(key, value); }
  public void putInt(String key, int value) { map.put(key, value); }
  public void putBoolean(String key, boolean value) { map.put(key, value); }
  public String getString(String key) { Object v = map.get(key); return v == null ? null : String.valueOf(v); }
  public int getInt(String key, int def) { Object v = map.get(key); return v instanceof Integer ? (Integer) v : def; }
  public boolean getBoolean(String key, boolean def) { Object v = map.get(key); return v instanceof Boolean ? (Boolean) v : def; }
}

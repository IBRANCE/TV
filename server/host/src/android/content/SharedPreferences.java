package android.content;

import java.util.Map;
import java.util.Set;

public interface SharedPreferences {
  String getString(String k, String d);
  int getInt(String k, int d);
  boolean getBoolean(String k, boolean d);
  long getLong(String k, long d);
  float getFloat(String k, float d);
  Set<String> getStringSet(String k, Set<String> d);
  Map<String, ?> getAll();
  boolean contains(String k);
  Editor edit();
  interface Editor {
    Editor putString(String k, String v);
    Editor putStringSet(String k, Set<String> v);
    Editor putInt(String k, int v);
    Editor putBoolean(String k, boolean v);
    Editor putLong(String k, long v);
    Editor putFloat(String k, float v);
    Editor remove(String k);
    Editor clear();
    boolean commit();
    void apply();
  }
}

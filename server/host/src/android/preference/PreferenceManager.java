package android.preference;

import android.content.Context;
import android.content.SharedPreferences;

/** JVM 宿主的最小 PreferenceManager：载荷用它读配置，默认值即可。 */
public final class PreferenceManager {
    private PreferenceManager() {
    }

    public static SharedPreferences getDefaultSharedPreferences(Context context) {
        return context.getSharedPreferences("meow_guard_prefs", 0);
    }
}

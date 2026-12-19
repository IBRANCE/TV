package android.content;
import android.content.pm.PackageManager;
import java.util.*;
public class Context {
  /*
   * 网盘 Cookie 种子表（2026-12-14）。
   *
   * Guard 系 spider 从 SharedPreferences("NewWexFnw_preferences") 读
   * Wex_quark_cookie / Wex_ucpan_cookie 等凭据；Android 上这份数据由原版 App
   * 的「配置中心」写入。JVM 宿主没有那个界面，所以由 ApiServer 在启动时把
   * data/netdisk-cookie.json 注入这里。
   *
   * 为什么用静态表而不是改 getSharedPreferences 的落盘：
   *   1) Application 实例可能不止一个（每个 jar 的 Init 各自 new），静态表让
   *      所有实例看到同一份；
   *   2) 原有 in-memory map 行为保持不变，不会影响其它依赖 SharedPreferences
   *      的 jar；
   *   3) 写入口只有一个（ApiServer 端点），落盘由 ApiServer 负责，格式可控。
   */
  private static final Map<String,String> SEED = new java.util.concurrent.ConcurrentHashMap<>();

  /*
   * companion 进程（外部 Guard 支持包内的 jvm.GuardServeMain）看不到主进程
   * 的种子表 —— 而 Guard 站的 detail/play 恰恰是转发到 companion 里跑的。
   * 所以 GuardShell 启动 companion 时用 MEOW_GUARD_PREFS 把偏好传进来
   * （格式 `key:<base64url>;key:<base64url>`），这里在类加载时解析，保证
   * InitOrigin 第一次读 SharedPreferences 前就绪。
   *
   * MEOW_NETDISK_COOKIES 是旧钩子（只有 Wex_* Cookie），保留兼容：手动起个
   * 临时 java 进程验网盘时还在用。
   */
  static {
    applyEnv("MEOW_GUARD_PREFS");
    applyEnv("MEOW_NETDISK_COOKIES");
  }

  /** 解析 `key:<base64url>;key:<base64url>` 形式的预置表。 */
  private static void applyEnv(String name) {
    try {
      String env = System.getenv(name);
      if (env == null || env.trim().isEmpty()) return;
      for (String part : env.split(";")) {
        int c = part.indexOf(':');
        if (c <= 0) continue;
        String k = part.substring(0, c).trim();
        String b64 = part.substring(c + 1).trim();
        if (k.isEmpty() || b64.isEmpty()) continue;
        try {
          byte[] raw = java.util.Base64.getUrlDecoder().decode(b64);
          if (raw.length > 0) {
            SEED.put(k, new String(raw, java.nio.charset.StandardCharsets.UTF_8));
          }
        } catch (Throwable ignored) {
        }
      }
    } catch (Throwable ignored) {
    }
  }

  /** ApiServer 调用：预置一个键（网盘 Cookie）。 */
  public static void seedPref(String k, String v) {
    if (k == null || k.isEmpty()) return;
    if (v == null || v.isEmpty()) SEED.remove(k);
    else SEED.put(k, v);
  }

  /** ApiServer 调用：清空全部种子（重载配置时用）。 */
  public static void clearSeed() { SEED.clear(); }

  /** 只读快照（端点回显状态用）。 */
  public static Map<String,String> seedSnapshot() { return new HashMap<>(SEED); }

  private final Map<String,Object> prefs = new HashMap<>();
  public SharedPreferences getSharedPreferences(String n, int m) {
    return new SharedPreferences() {
      public String getString(String k, String d) {
        // 先查种子表（网盘 Cookie 以外的键它一般是空的，无副作用）
        String s = SEED.get(k);
        if (s != null) return s;
        Object v = prefs.get(k);
        return v == null ? d : String.valueOf(v);
      }
      public int getInt(String k, int d) { Object v = prefs.get(k); return v == null ? d : (Integer) v; }
      public boolean getBoolean(String k, boolean d) { Object v = prefs.get(k); return v == null ? d : (Boolean) v; }
      public long getLong(String k, long d) { Object v = prefs.get(k); return v == null ? d : (Long) v; }
      public float getFloat(String k, float d) { Object v = prefs.get(k); return v == null ? d : (Float) v; }
      @SuppressWarnings("unchecked")
      public java.util.Set<String> getStringSet(String k, java.util.Set<String> d) { Object v = prefs.get(k); return v instanceof java.util.Set ? (java.util.Set<String>) v : d; }
      public java.util.Map<String, ?> getAll() { return new HashMap<>(prefs); }
      public boolean contains(String k) { return prefs.containsKey(k); }
      public Editor edit() {
        return new Editor() {
          private final Map<String,Object> tmp = new HashMap<>();
          public Editor putString(String k, String v) { tmp.put(k, v); return this; }
          public Editor putStringSet(String k, java.util.Set<String> v) { tmp.put(k, v); return this; }
          public Editor putInt(String k, int v) { tmp.put(k, v); return this; }
          public Editor putBoolean(String k, boolean v) { tmp.put(k, v); return this; }
          public Editor putLong(String k, long v) { tmp.put(k, v); return this; }
          public Editor putFloat(String k, float v) { tmp.put(k, v); return this; }
          public Editor remove(String k) { tmp.remove(k); return this; }
          public Editor clear() { tmp.clear(); return this; }
          public boolean commit() { prefs.putAll(tmp); return true; }
          public void apply() { commit(); }
        };
      }
    };
  }
  public PackageManager getPackageManager() { return new PackageManager(); }

  /**
   * 加固壳的 Go 代理 / 多线程初始化会读 ApplicationInfo（拿 uid、dataDir）。
   * 缺这个方法时初始化直接 NoSuchMethodError，日志只剩"Go 多线程启动失败"。
   */
  public android.content.pm.ApplicationInfo getApplicationInfo() {
    return new android.content.pm.ApplicationInfo();
  }
  public ContentResolver getContentResolver() { return new ContentResolver(); }
  public Object getSystemService(String n) {
    if ("wifi".equals(n)) return new android.net.wifi.WifiManager();
    if ("clipboard".equals(n)) {
      if (clipboard == null) clipboard = new ClipboardManager();
      return clipboard;
    }
    return null;
  }
  public String getPackageName() { return "com.github.tvbox.osc"; }

  /*
   * 缓存/文件目录：jar 里的网盘类（PanSou / AiPan / PanQuark 等）init 时就调
   * getFilesDir() 建索引目录，stub 缺这个方法直接 NoSuchMethodError →
   * 「该源在当前构建不可用」。JVM 上没有 App 私有目录，落系统临时目录即可；
   * 目录必须真实可写（这些类会往里写缓存文件）。
   */
  public java.io.File getFilesDir() { return stubDir("files"); }

  public java.io.File getCacheDir() { return stubDir("cache"); }

  /** 载荷的本地缓存库会先取数据库路径；JVM 上落到临时目录即可。 */
  public java.io.File getDatabasePath(String name) {
    java.io.File f = new java.io.File(stubDir("databases"), name);
    if (!f.exists()) f.getParentFile().mkdirs();
    return f;
  }

  public java.io.File getExternalFilesDir(String type) { return stubDir("files"); }

  private java.io.File stubDir(String name) {
    java.io.File f = new java.io.File(System.getProperty("java.io.tmpdir"), "meow-android/" + name);
    if (!f.exists()) f.mkdirs();
    return f;
  }
  public Context getApplicationContext() { return this; }

  private android.content.res.Resources resources;
  private ClipboardManager clipboard;

  public android.content.res.Resources getResources() {
    if (resources == null) resources = new android.content.res.Resources();
    return resources;
  }

  /** clipboard 必须给实例：jar 里拿到就 .setPrimaryClip()，返回 null 会 NPE。 */
  public ClipboardManager getClipboard() { return (ClipboardManager) getSystemService("clipboard"); }
}

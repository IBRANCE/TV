package android.os;

/**
 * android.os.Build 的 JVM 桩。
 *
 * <p>字段按「源包实际读什么」补：加固壳里的设备校验会读 {@code CPU_ABI} /
 * {@code SUPPORTED_ABIS}（已废弃但仍在字节码里直接取字段），缺字段是
 * {@code NoSuchFieldError: CPU_ABI} —— 这是 Error 不是 Exception，站点级
 * catch 兜不住，表现为整站初始化失败。
 */
public class Build {
  public static final String MODEL="PC", MANUFACTURER="generic", BRAND="generic", DEVICE="generic",
      PRODUCT="generic", HARDWARE="generic", ID="1", DISPLAY="1", FINGERPRINT="generic/1",
      BOARD="generic", BOOTLOADER="unknown", USER="generic", HOST="generic", TAGS="release-keys",
      TYPE="user", RADIO="unknown", SERIAL="unknown", TIME=String.valueOf(1L);
  public static final String CPU_ABI = "x86_64";
  public static final String CPU_ABI2 = "";
  public static final String[] SUPPORTED_ABIS = {"x86_64", "x86"};
  public static final String[] SUPPORTED_32_BIT_ABIS = {"x86"};
  public static final String[] SUPPORTED_64_BIT_ABIS = {"x86_64"};

  public static String getSerial() { return SERIAL; }

  public static class VERSION { public static final int SDK_INT=34; public static final String RELEASE="14"; }
  public static class VERSION_CODES { public static final int LOLLIPOP=21, M=23, N=24, O=26, P=28, Q=29, R=30; }
}

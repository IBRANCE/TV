package android.os;

public class Process {
  public static final int SYSTEM_UID = 1000;
  public static int myPid() { return (int) ProcessHandle.current().pid(); }
  public static int myTid() { return (int) Thread.currentThread().getId(); }
  public static void killProcess(int pid) {}
  public static void setThreadPriority(int priority) {}
  public static void sendSignal(int pid, int signal) {}
}

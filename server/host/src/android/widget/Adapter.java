package android.widget;

/** JVM 宿主的最小 Adapter 桩（Guard 载荷里的列表控件会引用）。 */
public interface Adapter {
    int getCount();
    Object getItem(int position);
    long getItemId(int position);
    boolean isEmpty();
}

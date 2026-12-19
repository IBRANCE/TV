package android.media;

public class MediaMetadataRetriever implements AutoCloseable {
  public void setDataSource(String path) {}
  public String extractMetadata(int keyCode) { return null; }
  public void release() {}
  @Override public void close() {}
}

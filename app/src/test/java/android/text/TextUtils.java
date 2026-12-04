package android.text;

/** A JVM stand-in for what Media3's muxer uses, so Fmp4Test can run the real muxer. */
public class TextUtils {
  public static boolean isEmpty(CharSequence s) { return s == null || s.length() == 0; }
  public static boolean equals(CharSequence a, CharSequence b) { return a == null ? b == null : b != null && a.toString().equals(b.toString()); }
}

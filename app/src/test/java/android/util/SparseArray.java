package android.util;

import java.util.TreeMap;

/** A JVM stand-in for what Media3's muxer uses, so Fmp4Test can run the real muxer. */
public class SparseArray<E> {
  private final TreeMap<Integer, E> map = new TreeMap<>();
  public SparseArray() {}
  public SparseArray(int capacity) {}
  public void append(int key, E value) { map.put(key, value); }
  public void put(int key, E value) { map.put(key, value); }
  public E get(int key) { return map.get(key); }
  public int size() { return map.size(); }
  public E valueAt(int index) { return (E) map.values().toArray()[index]; }
  public int keyAt(int index) { return (Integer) map.keySet().toArray()[index]; }
  public void clear() { map.clear(); }
}

// Synthetic wide-feed generator used for docs/SIZING.md: java tools/WideGen.java <outDir> <prefix: trades*|portfolio*> <rows> <columns>
import java.io.*; import java.nio.file.*; import java.util.*;
public class WideGen {
  // args: outDir prefix rows cols
  public static void main(String[] a) throws Exception {
    Path dir = Paths.get(a[0]); String pre = a[1]; long rows = Long.parseLong(a[2]); int cols = Integer.parseInt(a[3]);
    String[] vocab = new String[64]; for (int i=0;i<64;i++) vocab[i] = "VAL_"+Integer.toString(i*7919,36).toUpperCase();
    try (Writer wa = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(dir.resolve(pre+"_A.csv").toFile())), 1<<20);
         Writer wb = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(dir.resolve(pre+"_B.csv").toFile())), 1<<20)) {
      StringBuilder h = new StringBuilder(pre.startsWith("port") ? "portfolio_id" : "trade_id,portfolio_id");
      int fixed = pre.startsWith("port") ? 1 : 2;
      for (int c=fixed;c<cols;c++) h.append(',').append(c%4==3 ? "attr_" : (c%10==9 ? "date_" : "m_")).append(c);
      h.append('\n'); wa.write(h.toString()); wb.write(h.toString());
      SplittableRandom r = new SplittableRandom(42);
      StringBuilder sa = new StringBuilder(cols*10), sb = new StringBuilder(cols*10);
      long added = 0;
      for (long i=0;i<rows;i++) {
        sa.setLength(0); sb.setLength(0);
        String id = pre.startsWith("port") ? String.format("P%08d", i) : String.format("TRD%010d", i);
        sa.append(id); if (fixed==2) sa.append(",P").append(String.format("%05d", i%20000));
        int roll = r.nextInt(1000);           // 0..4 removed in B, 5..14 changed, rest equal
        boolean changed = roll>=5 && roll<15;
        int chgCol = fixed + r.nextInt(cols-fixed);
        String ra = sa.toString(); sb.append(ra);
        sa.setLength(0); sb.setLength(0); sa.append(ra); sb.append(ra);
        for (int c=fixed;c<cols;c++) {
          String v;
          if (c%4==3) v = vocab[r.nextInt(64)];
          else if (c%10==9) { int mo = 1+r.nextInt(12); v = "2026-" + (mo<10?"0":"") + mo + "-1" + r.nextInt(10); }
          else { long x = r.nextLong(100_000_000L); v = (x/100) + "." + (x%100<10?"0":"") + (x%100); }
          sa.append(',').append(v);
          if (changed && c==chgCol) sb.append(',').append(c%4==3 ? "CHANGED" : (c%10==9 ? "2027-01-01" : "1.5")); else sb.append(',').append(v);
        }
        sa.append('\n'); sb.append('\n');
        wa.append(sa);
        if (roll>=5) wb.append(sb);
        if (roll<5) { // add a new row in B instead
          String nid = pre.startsWith("port") ? String.format("N%08d", i) : String.format("NEW%010d", i);
          wb.append(nid).append(sb, id.length(), sb.length());
        }
      }
    }
  }
}

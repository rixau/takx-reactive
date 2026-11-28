// Prints ATAK's own CoordinateFormatUtilities output for each input point (tab-separated, non-ASCII escaped),
// or with --parse, its convert() result for each MGRS/UTM string. Run by generate.sh.
import com.atakmap.coremap.conversions.*;
import com.atakmap.coremap.maps.coords.*;
import java.nio.file.*; import java.util.*;
public class AtakGen {
  static String esc(String s){ if(s==null) return "<null>"; StringBuilder b=new StringBuilder(); for(char c: s.toCharArray()){ if(c<32||c>126) b.append(String.format("\\u%04x",(int)c)); else b.append(c);} return b.toString(); }
  static String conv(String s, CoordinateFormat f){ try { GeoPoint p = CoordinateFormatUtilities.convert(s, f); return p==null?"null":(p.getLatitude()+","+p.getLongitude()); } catch(Exception e){ return "ERR:"+e.getClass().getSimpleName(); } }
  static String fmt(GeoPoint p, CoordinateFormat f){ try { return esc(CoordinateFormatUtilities.formatToString(p,f)); } catch(Exception e){ return "ERR:"+e.getClass().getSimpleName(); } }
  public static void main(String[] a) throws Exception {
    if (a.length > 0 && a[0].equals("--parse")) {
      for (String line : Files.readAllLines(Paths.get(a[1]))) { String[] t=line.split("\t",2); System.out.println(conv(t[1], t[0].equals("mgrs")?CoordinateFormat.MGRS:CoordinateFormat.UTM)); }
      return;
    }
    for (String line : Files.readAllLines(Paths.get(a[0]))) {
      String[] t=line.trim().split(" "); double lat=Double.parseDouble(t[0]), lng=Double.parseDouble(t[1]);
      GeoPoint p=new GeoPoint(lat,lng);
      String mgrs=CoordinateFormatUtilities.formatToString(p,CoordinateFormat.MGRS), utm=CoordinateFormatUtilities.formatToString(p,CoordinateFormat.UTM);
      System.out.println(String.join("\t", fmt(p,CoordinateFormat.MGRS), fmt(p,CoordinateFormat.UTM), fmt(p,CoordinateFormat.DD), fmt(p,CoordinateFormat.DM), fmt(p,CoordinateFormat.DMS), conv(mgrs,CoordinateFormat.MGRS), conv(utm,CoordinateFormat.UTM)));
    }
  }
}

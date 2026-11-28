// Prints TAKX's native geodesic distance and bearing for each input pair. Run by generate.sh.
import gov.tak.api.engine.map.coords.*; import java.nio.file.*;
public class TakxDist { public static void main(String[] a) throws Exception {
  com.atakmap.map.EngineLibrary.initialize();
  for (String line : Files.readAllLines(Paths.get(a[0]))) { String[] t=line.trim().split(" ");
    GeoPoint p=new GeoPoint(Double.parseDouble(t[0]),Double.parseDouble(t[1])), q=new GeoPoint(Double.parseDouble(t[2]),Double.parseDouble(t[3]));
    System.out.println(GeoCalculations.distance(p,q)+" "+GeoCalculations.bearing(p,q)); } } }

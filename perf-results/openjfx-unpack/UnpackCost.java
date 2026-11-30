import java.nio.file.*;

/** Times OpenJFX's native-library unpack: NativeLibLoader extracts each .so from its jar into
 *  <user.home>/.openjfx/cache/<version>/ on first load and reuses it afterwards. Prints ms per library and the total. */
public class UnpackCost {
    public static void main(String[] a) throws Exception {
        String[] libs = {"glass", "glassgtk3", "prism_es2", "prism_sw", "javafx_font", "javafx_iio", "decora_sse", "jfxwebkit"}; // jfxmedia is left out: the WebView loads it only for <audio>/<video>
        Class<?> c = Class.forName("com.sun.glass.utils.NativeLibLoader");
        var m = c.getMethod("loadLibrary", String.class);
        long t0 = System.nanoTime();
        StringBuilder b = new StringBuilder("{\"libs\":{");
        for (int i = 0; i < libs.length; i++) {
            long t = System.nanoTime();
            m.invoke(null, libs[i]);
            b.append(i == 0 ? "" : ",").append('"').append(libs[i]).append("\":").append((System.nanoTime() - t) / 1_000_000.0);
        }
        b.append("},\"totalMs\":").append((System.nanoTime() - t0) / 1_000_000.0).append('}');
        System.out.println(b);
    }
}

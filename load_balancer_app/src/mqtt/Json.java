import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

public class Json {
    private static final Gson G = new GsonBuilder().serializeNulls().create();
    public static String to(Object o) { return G.toJson(o); }
    public static <T> T from(String s, Class<T> cls) { return G.fromJson(s, cls); }
}
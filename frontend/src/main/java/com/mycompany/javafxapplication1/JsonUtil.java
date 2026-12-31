package com.mycompany.javafxapplication1;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

public class JsonUtil {
    private static final Gson G = new GsonBuilder().serializeNulls().create();

    public static String toJson(Object o) {
        return G.toJson(o);
    }

    public static <T> T fromJson(String s, Class<T> cls) {
        return G.fromJson(s, cls);
    }
}
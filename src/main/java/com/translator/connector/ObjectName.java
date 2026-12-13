package com.translator.connector;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Exact PostgreSQL identifier components for grants, observations and physical mappings.
 * @author navneet.prabhakar
 */
public record ObjectName(String schema, String name) {
    private static final Pattern PART=Pattern.compile("\\G(?:[A-Za-z_][A-Za-z0-9_$]*|\"[A-Za-z0-9_.$ ]+\")(?=\\.|$)");

    public static List<String> parts(String input) {
        if (input==null || input.isBlank() || input.length()>200) throw new IllegalArgumentException("Invalid name");
        var result=new ArrayList<String>();
        var matcher=PART.matcher(input);
        int offset=0;
        while (offset<input.length()) {
            if (!matcher.find(offset)) throw new IllegalArgumentException("Invalid identifier");
            String value=matcher.group().replace("\"","");
            if (value.isBlank() || value.length()>63) throw new IllegalArgumentException("Invalid identifier");
            result.add(value);
            offset=matcher.end()+1;
        }
        if (offset!=input.length()+1 || result.size()>3) throw new IllegalArgumentException("Invalid name");
        return List.copyOf(result);
    }

    public static ObjectName parse(String input) {
        var values=parts(input);
        if (values.size()!=2) throw new IllegalArgumentException("Expected schema and object");
        return new ObjectName(values.getFirst(),values.getLast());
    }

    private static String component(String name) {
        return name.matches("[A-Za-z_][A-Za-z0-9_$]*") ? name : "\""+name+"\"";
    }

    @Override public String toString() { return component(schema)+"."+component(name); }
}

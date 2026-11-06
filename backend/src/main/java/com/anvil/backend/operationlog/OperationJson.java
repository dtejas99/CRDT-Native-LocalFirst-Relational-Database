package com.anvil.backend.operationlog;

import com.anvil.backend.relational.Column;
import com.anvil.backend.relational.ForeignKey;
import com.anvil.backend.relational.TableDef;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Iterator;
import java.util.Map;

/**
 * Serializes operations to JSON. This is the "wire format": the size of this text is what
 * ANVIL reports as the delta payload size.
 */
public final class OperationJson {
    private OperationJson() {
    }

    public static String toJson(Collection<Operation> ops) {
        StringBuilder sb = new StringBuilder("[");
        Iterator<Operation> it = ops.iterator();
        while (it.hasNext()) {
            write(sb, it.next());
            if (it.hasNext()) sb.append(',');
        }
        return sb.append(']').toString();
    }

    public static String toJson(Operation op) {
        StringBuilder sb = new StringBuilder();
        write(sb, op);
        return sb.toString();
    }

    public static int byteSize(String json) {
        return json.getBytes(StandardCharsets.UTF_8).length;
    }

    private static void write(StringBuilder sb, Operation op) {
        sb.append("{\"opId\":");
        value(sb, op.opId());
        sb.append(",\"peerId\":");
        value(sb, op.peerId());
        sb.append(",\"seq\":").append(op.seq());
        sb.append(",\"hlc\":[").append(op.hlc().physical()).append(',').append(op.hlc().logical()).append(']');
        sb.append(",\"type\":");
        value(sb, op.type().name());
        sb.append(",\"table\":");
        value(sb, op.table());
        sb.append(",\"key\":");
        value(sb, op.key());
        sb.append(",\"fields\":");
        value(sb, op.fields());
        if (op.tableDef() != null) {
            sb.append(",\"tableDef\":");
            tableDef(sb, op.tableDef());
        }
        sb.append(",\"context\":");
        value(sb, op.context());
        sb.append('}');
    }

    private static void tableDef(StringBuilder sb, TableDef d) {
        sb.append("{\"name\":");
        value(sb, d.name());
        sb.append(",\"columns\":[");
        boolean first = true;
        for (Column c : d.columns()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"name\":");
            value(sb, c.name());
            sb.append(",\"type\":\"").append(c.type()).append("\",\"notNull\":").append(c.notNull()).append('}');
        }
        sb.append("],\"primaryKey\":");
        value(sb, d.primaryKey());
        sb.append(",\"unique\":");
        value(sb, d.uniqueColumns());
        sb.append(",\"foreignKeys\":[");
        first = true;
        for (ForeignKey f : d.foreignKeys()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"column\":");
            value(sb, f.column());
            sb.append(",\"refTable\":");
            value(sb, f.refTable());
            sb.append(",\"refColumn\":");
            value(sb, f.refColumn());
            sb.append('}');
        }
        sb.append("]}");
    }

    private static void value(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Number || v instanceof Boolean) {
            sb.append(v);
        } else if (v instanceof Map<?, ?> m) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                value(sb, String.valueOf(e.getKey()));
                sb.append(':');
                value(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof Collection<?> c) {
            sb.append('[');
            boolean first = true;
            for (Object o : c) {
                if (!first) sb.append(',');
                first = false;
                value(sb, o);
            }
            sb.append(']');
        } else {
            string(sb, String.valueOf(v));
        }
    }

    private static void string(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }
}

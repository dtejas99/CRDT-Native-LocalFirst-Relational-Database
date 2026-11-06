package com.anvil.backend.relational;

import java.util.List;

/** Result of a SELECT. */
public record QueryResult(List<String> columns, List<List<Object>> rows) {
}

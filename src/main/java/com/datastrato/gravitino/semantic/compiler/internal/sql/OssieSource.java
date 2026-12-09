/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.parser.SqlParserPos;

/** Splits declared source names into SQL identifier parts, including quoted catalog names. */
final class OssieSource {
  private static final Pattern PART =
      Pattern.compile(
          "\"((?:[^\"]|\"\")+)\"|`((?:[^`]|``)+)`|([\\p{L}\\p{Nd}_][\\p{L}\\p{Nd}_$-]*)");

  private OssieSource() {}

  @Nullable
  static SqlIdentifier parseIdentifier(String text) {
    Matcher parts = PART.matcher(text);
    List<String> names = new ArrayList<>();
    int next = 0;
    while (next < text.length()) {
      parts.region(next, text.length());
      if (!parts.lookingAt()) {
        break;
      }
      String name = parts.group(1);
      if (name != null) {
        name = name.replace("\"\"", "\"");
      } else if (parts.group(2) != null) {
        name = parts.group(2).replace("``", "`");
      } else {
        name = parts.group(3);
      }
      names.add(name);
      next = parts.end();
      if (next == text.length()) {
        return new SqlIdentifier(names, SqlParserPos.QUOTED_ZERO);
      }
      if (text.charAt(next++) != '.') {
        break;
      }
    }
    return null;
  }
}

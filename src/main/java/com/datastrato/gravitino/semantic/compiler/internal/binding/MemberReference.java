/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.semantic.compiler.internal.binding;

import static com.datastrato.gravitino.semantic.compiler.internal.sql.SqlTokenPatterns.DOUBLE_QUOTED;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Member;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/** A query reference with one identifier or a dataset qualifier and a member identifier. */
public final class MemberReference {
  private static final String PART = "(" + DOUBLE_QUOTED + "|[^.\"]+)";
  private static final Pattern REFERENCE = Pattern.compile("(?:" + PART + "\\.)?" + PART);

  private final String text;
  @Nullable private final String qualifier;
  @Nullable private final String member;

  /**
   * @param text a reference as written in the query
   */
  public MemberReference(String text) {
    this.text = text;
    Matcher match = REFERENCE.matcher(text);
    if (match.matches()) {
      qualifier = match.group(1);
      member = match.group(2);
    } else {
      qualifier = null;
      member = null;
    }
  }

  /**
   * @param index loaded model
   * @return the dataset spelling used by the index, or null for an unqualified reference
   */
  @Nullable
  public String dataset(ModelIndex index) {
    if (qualifier == null) {
      return null;
    }
    String resolved = index.queryDataset(qualifier);
    return resolved == null ? qualifier : resolved;
  }

  /**
   * @return the member identifier, including any SQL identifier delimiters
   */
  @Nullable
  public String member() {
    return member;
  }

  /**
   * @return the final identifier with any delimiters retained for name comparison
   */
  public String outputIdentifier() {
    return member == null ? text : member;
  }

  /**
   * @param index loaded model
   * @return the field named by this qualified reference, or null
   */
  @Nullable
  public Member field(ModelIndex index) {
    return qualifier == null ? null : index.field(dataset(index), member);
  }

  /**
   * @param index loaded model
   * @return the metric in the scope selected by the reference, or null
   */
  @Nullable
  public Member metric(ModelIndex index) {
    if (member == null) {
      return null;
    }
    if (qualifier != null) {
      return index.datasetMetric(dataset(index), member);
    }
    return index.queryMetric(member);
  }
}

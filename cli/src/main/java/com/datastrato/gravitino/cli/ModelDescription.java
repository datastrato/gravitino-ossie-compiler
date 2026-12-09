/*
 * Copyright 2026 Datastrato Inc.
 */
package com.datastrato.gravitino.cli;

import com.datastrato.gravitino.semantic.compiler.api.OssieModel;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Dataset;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.DialectExpression;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Member;
import com.datastrato.gravitino.semantic.compiler.api.OssieModel.Relationship;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import javax.annotation.Nullable;

/** Query-relevant model metadata, independent of installed dialect plugins and physical sources. */
final class ModelDescription {
  private ModelDescription() {}

  static ObjectNode describe(OssieModel model, ObjectMapper mapper) {
    ObjectNode result = mapper.createObjectNode();
    result.put("model", model.name());
    optional(result, "description", model.description());
    ArrayNode datasets = result.putArray("datasets");
    for (Dataset dataset : model.datasets()) {
      ObjectNode item = datasets.addObject();
      item.put("name", dataset.name());
      item.put("source", dataset.source());
      optional(item, "description", dataset.description());
      ArrayNode fields = item.putArray("fields");
      for (Member field : dataset.fields()) {
        ObjectNode member = fields.addObject();
        member.put("name", field.name());
        optional(member, "label", field.document().path("label").textValue());
        optional(member, "description", field.document().path("description").textValue());
        optional(member, "datatype", field.datatype());
        if (field.document().has("dimension")) {
          member
              .putObject("dimension")
              .put("isTime", field.document().path("dimension").path("is_time").asBoolean());
        }
        ArrayNode dialects = member.putArray("dialects");
        for (DialectExpression expression : field.expressions()) {
          dialects.add(expression.dialect());
        }
      }
      putMetrics(item.putArray("metrics"), dataset.metrics());
    }
    putMetrics(result.putArray("metrics"), model.metrics());
    ArrayNode relationships = result.putArray("relationships");
    {
      for (Relationship relationship : model.relationships()) {
        ObjectNode item = relationships.addObject();
        item.put("name", relationship.name());
        item.put("from", relationship.from());
        item.put("to", relationship.to());
        item.set("fromColumns", mapper.valueToTree(relationship.fromColumns()));
        item.set("toColumns", mapper.valueToTree(relationship.toColumns()));
      }
    }
    return result;
  }

  private static void putMetrics(ArrayNode metrics, List<Member> members) {
    for (Member metric : members) {
      ObjectNode item = metrics.addObject();
      item.put("name", metric.name());
      optional(item, "description", metric.document().path("description").textValue());
      optional(item, "datatype", metric.datatype());
      ArrayNode expressions = item.putArray("expressions");
      for (DialectExpression expression : metric.expressions()) {
        expressions
            .addObject()
            .put("dialect", expression.dialect())
            .put("expression", expression.expression());
      }
    }
  }

  private static void optional(ObjectNode target, String name, @Nullable String value) {
    if (value != null) {
      target.put(name, value);
    }
  }
}

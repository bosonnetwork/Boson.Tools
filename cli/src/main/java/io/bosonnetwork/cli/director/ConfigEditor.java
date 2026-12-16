/*
 * Copyright (c) 2026 -      bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package io.bosonnetwork.cli.director;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.dataformat.yaml.YAMLParser;

import io.bosonnetwork.cli.common.CliException;
import io.bosonnetwork.json.Json;

/** Edits block mappings using YAML token locations so surrounding lines keep their original text. */
final class ConfigEditor {
	private final Path path;
	private final List<String> lines;

	ConfigEditor(Path path, List<String> lines) {
		this.path = path;
		this.lines = lines;
	}

	void set(String key, List<String> valueLines) {
		String[] parts = key.split("\\.");
		Entry parent = null;
		Node mapping = readRoot();
		int depth = 0;
		while (depth < parts.length - 1) {
			editableMapping(mapping);
			Entry child = mapping.fields().get(parts[depth]);
			if (child == null)
				break;
			editableEntry(child);
			parent = child;
			mapping = child.value();
			depth++;
		}

		editableMapping(mapping);
		int indent = parent == null ? 0 : parent.indent() + 2;
		int line = parent == null ? rootInsertionLine(mapping) : parent.lastLine() + 1;
		Entry existing = mapping.fields().get(parts[depth]);
		if (existing != null) {
			editableEntry(existing);
			indent = existing.indent();
			line = existing.line();
			lines.subList(line, existing.lastLine() + 1).clear();
		} else if (!mapping.fields().isEmpty()) {
			Entry first = mapping.fields().values().iterator().next();
			if (!standaloneKey(first))
				throw cannotEdit("Use a separate line for each key in the mapping being edited.");
			indent = first.indent();
		}
		if (parent == null && existing == null && line > 0 && line == lines.size() && !lines.get(line - 1).isBlank())
			lines.add(line++, "");
		for (; depth < parts.length - 1; depth++, indent += 2)
			lines.add(line++, " ".repeat(indent) + parts[depth] + ":");
		String prefix = " ".repeat(indent);
		lines.add(line++, prefix + parts[depth] + ":" + valueLines.get(0));
		for (String item : valueLines.subList(1, valueLines.size()))
			lines.add(line++, prefix + item);
	}

	boolean unset(String key) {
		Node mapping = readRoot();
		Entry entry = null;
		for (String part : key.split("\\.")) {
			entry = mapping.fields().get(part);
			if (entry == null)
				return false;
			editableMapping(mapping);
			editableEntry(entry);
			mapping = entry.value();
		}
		lines.subList(entry.line(), entry.lastLine() + 1).clear();
		return true;
	}

	void validate() {
		readRoot();
	}

	private Node readRoot() {
		try (YAMLParser parser = (YAMLParser) Json.yamlMapper().getFactory().createParser(String.join("\n", lines))) {
			parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
			if (parser.nextToken() == null)
				return new Node(Map.of(), lines.size() - 1, true, false);
			if (parser.currentToken() != JsonToken.START_OBJECT)
				throw cannotEdit("The file must contain a YAML mapping.");
			Node root = readNode(parser);
			if (parser.nextToken() != null)
				throw cannotEdit("The file must contain one YAML document.");
			return root;
		} catch (IOException e) {
			throw cannotEdit("Check the YAML syntax and make sure each setting appears only once.");
		}
	}

	private static Node readNode(YAMLParser parser) throws IOException {
		JsonToken token = parser.currentToken();
		JsonLocation start = parser.currentTokenLocation();
		JsonLocation end = parser.currentLocation();
		boolean decorated = parser.isCurrentAlias() || parser.getObjectId() != null || parser.getTypeId() != null;
		Map<String, Entry> children = Map.of();
		int lastLine = lastLine(start, end);
		boolean blockMapping = token == JsonToken.START_OBJECT && start.getCharOffset() == end.getCharOffset();
		boolean mapping = blockMapping || (token == JsonToken.VALUE_NULL && start.getCharOffset() == end.getCharOffset());
		if (token == JsonToken.START_OBJECT) {
			children = new LinkedHashMap<>();
			while (parser.nextToken() == JsonToken.FIELD_NAME) {
				String key = parser.currentName();
				JsonLocation location = parser.currentTokenLocation();
				parser.nextToken();
				Entry entry = new Entry(location.getLineNr() - 1, location.getColumnNr() - 1, readNode(parser));
				children.put(key, entry);
				lastLine = entry.lastLine();
			}
		} else if (token == JsonToken.START_ARRAY) {
			while (parser.nextToken() != JsonToken.END_ARRAY) {
				JsonLocation itemStart = parser.currentTokenLocation();
				Node item = readNode(parser);
				int itemLastLine = item.lastLine();
				if (parser.currentToken() == JsonToken.VALUE_NULL
						&& itemStart.getCharOffset() == parser.currentLocation().getCharOffset()
						&& itemStart.getColumnNr() > 1)
					itemLastLine = Math.max(itemLastLine, itemStart.getLineNr() - 1);
				lastLine = Math.max(lastLine, itemLastLine);
			}
		}
		// Flow collections have a real closing token. Block collections end just before the next key.
		if (token.isStructStart() && parser.currentTokenLocation().getCharOffset() != parser.currentLocation().getCharOffset())
			lastLine = Math.max(lastLine, lastLine(parser.currentTokenLocation(), parser.currentLocation()));
		return new Node(children, lastLine, mapping, decorated);
	}

	private static int lastLine(JsonLocation start, JsonLocation end) {
		if (start.getCharOffset() == end.getCharOffset())
			return start.getLineNr() - 2;
		return end.getLineNr() - (end.getColumnNr() == 1 ? 2 : 1);
	}

	private int rootInsertionLine(Node root) {
		for (int i = root.lastLine() + 1; i < lines.size(); i++) {
			String trimmed = lines.get(i).strip();
			if (!trimmed.isEmpty() && !trimmed.startsWith("#"))
				return root.lastLine() + 1;
		}
		return lines.size();
	}

	private void editableMapping(Node mapping) {
		if (!mapping.editableMapping() || mapping.decorated())
			throw cannotEdit("Use block-style mappings for the settings being edited.");
	}

	private void editableEntry(Entry entry) {
		if (entry.value().decorated() || !standaloneKey(entry))
			throw cannotEdit("Use a separate line for the setting without YAML anchors, aliases or tags.");
	}

	private boolean standaloneKey(Entry entry) {
		return lines.get(entry.line()).substring(0, entry.indent()).isBlank();
	}

	private CliException cannotEdit(String hint) {
		return CliException.failed("Cannot edit the configuration file " + path + ".", hint);
	}

	private record Entry(int line, int indent, Node value) {
		int lastLine() {
			return Math.max(line, value.lastLine());
		}
	}

	private record Node(Map<String, Entry> fields, int lastLine, boolean editableMapping, boolean decorated) {
	}
}

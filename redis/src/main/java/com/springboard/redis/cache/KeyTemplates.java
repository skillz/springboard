package com.springboard.redis.cache;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

import com.google.common.base.Preconditions;

/**
 * Parses {@code %{name}} key templates once and fills them positionally; backs {@link CacheKeyFormatter}.
 *
 * <p>The parsed-template cache holds at most {@link #MAX_CACHED_TEMPLATES}: templates are meant to be
 * constants, and one built per call (an id concatenated in) would otherwise grow it with every id
 * seen. A template with no placeholder isn't cached at all; past the cap, templates are parsed on
 * every call.
 */
final class KeyTemplates {

	static final int MAX_CACHED_TEMPLATES = 10_000;

	private static final String DELIMITER = ":";
	private static final String PLACEHOLDER_START = "%{";
	private static final Pattern PLACEHOLDER = Pattern.compile("%\\{(\\w+)}");

	private final ConcurrentMap<String, ParsedTemplate> parsed = new ConcurrentHashMap<>();

	String format(String prefix, String keyFormat, String... args) {
		Preconditions.checkArgument(StringUtils.isNotBlank(keyFormat), "CacheKeyFormatter: keyFormat must not be blank");
		ParsedTemplate template = parse(keyFormat);
		Preconditions.checkArgument(args.length == template.slotCount(),
				"CacheKeyFormatter: template '%s' expects %s args, got %s", keyFormat, template.slotCount(), args.length);

		StringBuilder key = new StringBuilder(prefix.length() + 1 + keyFormat.length() + args.length * 8)
				.append(prefix).append(DELIMITER);
		int slot = 0;
		for (Segment segment : template.segments()) {
			switch (segment) {
				case Segment.Literal(String text) -> key.append(text);
				case Segment.Slot(String name) -> {
					String value = args[slot];
					Preconditions.checkArgument(StringUtils.isNotBlank(value),
							"CacheKeyFormatter: arg at index %s (placeholder '%s') in template '%s' is null or blank",
							slot, name, keyFormat);
					key.append(value);
					slot++;
				}
			}
		}
		return key.toString();
	}

	ParsedTemplate parse(String template) {
		ParsedTemplate cached = parsed.get(template);
		if (cached != null) {
			return cached;
		}
		ParsedTemplate fresh = split(template);
		if (!template.contains(PLACEHOLDER_START) || parsed.size() >= MAX_CACHED_TEMPLATES) {
			return fresh;
		}
		ParsedTemplate raced = parsed.putIfAbsent(template, fresh);
		return raced != null ? raced : fresh;
	}

	int cachedTemplates() {
		return parsed.size();
	}

	private ParsedTemplate split(String template) {
		Matcher matcher = PLACEHOLDER.matcher(template);
		List<Segment> segments = new ArrayList<>();
		int slots = 0;
		int cursor = 0;
		while (matcher.find()) {
			if (matcher.start() > cursor) {
				segments.add(new Segment.Literal(template.substring(cursor, matcher.start())));
			}
			segments.add(new Segment.Slot(matcher.group(1)));
			slots++;
			cursor = matcher.end();
		}
		if (cursor < template.length()) {
			segments.add(new Segment.Literal(template.substring(cursor)));
		}
		return new ParsedTemplate(List.copyOf(segments), slots);
	}

	sealed interface Segment {

		record Literal(String text) implements Segment {
		}

		record Slot(String name) implements Segment {
		}
	}

	record ParsedTemplate(List<Segment> segments, int slotCount) {
	}
}

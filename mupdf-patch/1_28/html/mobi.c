// Copyright (C) 2004-2025 Artifex Software, Inc.
//
// This file is part of MuPDF.
//
// MuPDF is free software: you can redistribute it and/or modify it under the
// terms of the GNU Affero General Public License as published by the Free
// Software Foundation, either version 3 of the License, or (at your option)
// any later version.
//
// MuPDF is distributed in the hope that it will be useful, but WITHOUT ANY
// WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
// FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
// details.
//
// You should have received a copy of the GNU Affero General Public License
// along with MuPDF. If not, see <https://www.gnu.org/licenses/agpl-3.0.en.html>
//
// Alternative licensing terms are available from the licensor.
// For commercial licensing, see <https://www.artifex.com/> or contact
// Artifex Software, Inc., 39 Mesa Street, Suite 108A, San Francisco,
// CA 94129, USA, for further information.

#include "mupdf/fitz.h"
#include "html-imp.h"
#include "../fitz/xml-imp.h"

#include <string.h>
#include <stdlib.h>
#include <ctype.h>

#define FORMAT_HTML 1
#define FORMAT_TEXT 2

#define COMPRESSION_NONE 1
#define COMPRESSION_PALMDOC 2
#define COMPRESSION_HUFF_CDIC 17480

#define TEXT_ENCODING_LATIN_1 0
#define TEXT_ENCODING_1252 1252
#define TEXT_ENCODING_UTF8 65001

#define MOBI_TYPE_MOBIPOCKET 2
#define MOBI_TYPE_MOBIPOCKET_PERIODICAL 3
#define MOBI_TYPE_KINDLEGEN_PERIODICAL 257
#define MOBI_TYPE_NEWS 258
#define MOBI_TYPE_NEWS_FEED 259
#define MOBI_TYPE_NEWS_MAGAZINE 260
#define MOBI_TYPE_KF8 232

static void
skip_bytes(fz_context *ctx, fz_stream *stm, size_t len)
{
	size_t skipped = fz_skip(ctx, stm, len);
	if (skipped < len)
		fz_throw(ctx, FZ_ERROR_FORMAT, "premature end in data");
}

static void
mobi_read_text_none(fz_context *ctx, fz_buffer *out, fz_stream *stm, uint32_t size)
{
	unsigned char buf[4096];
	size_t n;
	if (size > 4096)
		fz_throw(ctx, FZ_ERROR_FORMAT, "text block too large");
	n = fz_read(ctx, stm, buf, size);
	if (n < size)
		fz_warn(ctx, "premature end in mobi uncompressed text data");
	fz_append_data(ctx, out, buf, n);
}

static void
mobi_read_text_palmdoc(fz_context *ctx, fz_buffer *out, fz_stream *stm, uint32_t size)
{
	// https://wiki.mobileread.com/wiki/PalmDOC
	size_t end = out->len + size;
	while (out->len < end)
	{
		int c = fz_read_byte(ctx, stm);
		if (c == EOF)
			break;
		if (c >= 0x01 && c <= 0x08)
		{
			unsigned char buf[8];
			size_t n = fz_read(ctx, stm, buf, c);
			fz_append_data(ctx, out, buf, n);
			if (n < (size_t) c)
				break;
		}
		else if (c <= 0x7f)
		{
			fz_append_byte(ctx, out, c);
		}
		else if (c >= 0x80 && c <= 0xbf)
		{
			int cc, x, distance, length;
			cc = fz_read_byte(ctx, stm);
			if (cc == EOF)
				break;
			x = (c << 8) | cc;
			distance = (x >> 3) & 0x7ff;
			length = (x & 7) + 3;
			if (distance > 0 && (size_t)distance <= out->len)
			{
				int i;
				int p = (int)(out->len - distance);
				for (i = 0; i < length; ++i)
					fz_append_byte(ctx, out, out->data[p + i]);
			}
		}
		else if (c >= 0xc0 && c <= 0xff)
		{
			fz_append_byte(ctx, out, ' ');
			fz_append_byte(ctx, out, c ^ 0x80);
		}
	}

	if (out->len < end)
		fz_warn(ctx, "premature end in mobi palmdoc data");
}

static uint32_t
mobi_read_data(fz_context *ctx, fz_buffer *out, fz_stream *stm, uint32_t *offset, uint32_t total_count, int format, int *mobi_type_out, uint32_t *mobi_version_out)
{
	// https://wiki.mobileread.com/wiki/MOBI
	uint32_t compression, text_length, record_count, text_encoding, mobi_type, mobi_version = 0, i;
	unsigned char buf[4];
	fz_range range = { 0 };
	fz_stream *rec = NULL;
	size_t n;

	fz_var(rec);

	fz_try(ctx)
	{
		range.offset = offset[0];
		range.length = offset[1] - offset[0];
		rec = fz_open_range_filter(ctx, stm, &range, 1);

		// PalmDOC header
		compression = fz_read_uint16(ctx, rec);
		skip_bytes(ctx, rec, 2);
		text_length = fz_read_uint32(ctx, rec);
		record_count = fz_read_uint16(ctx, rec);
		skip_bytes(ctx, rec, 2);
		skip_bytes(ctx, rec, 2); // encryption
		skip_bytes(ctx, rec, 2);

		// Optional MOBI header
		text_encoding = TEXT_ENCODING_LATIN_1;
		mobi_type = MOBI_TYPE_MOBIPOCKET;
		n = fz_read(ctx, rec, buf, 4);
		if (n == 4 && !memcmp(buf, "MOBI", 4))
		{
			uint32_t header_len;
			header_len = fz_read_uint32(ctx, rec); // MOBI header length
			(void)header_len;
			mobi_type = fz_read_uint32(ctx, rec);
			text_encoding = fz_read_uint32(ctx, rec);
			skip_bytes(ctx, rec, 4); // unique id
			mobi_version = fz_read_uint32(ctx, rec);

			if (mobi_type_out)
				*mobi_type_out = mobi_type;
		}
		if (mobi_version_out)
			*mobi_version_out = mobi_version;
	}
	fz_always(ctx)
		fz_drop_stream(ctx, rec);
	fz_catch(ctx)
		fz_rethrow(ctx);

	if (compression != COMPRESSION_NONE && compression != COMPRESSION_PALMDOC)
		fz_throw(ctx, FZ_ERROR_FORMAT, "unknown compression method");
	if (text_encoding != TEXT_ENCODING_LATIN_1 &&
		text_encoding != TEXT_ENCODING_1252 &&
		text_encoding != TEXT_ENCODING_UTF8)
		fz_throw(ctx, FZ_ERROR_FORMAT, "unknown text encoding");

	for (i = 1; i <= record_count && i < total_count; ++i)
	{
		uint32_t remain = text_length - (uint32_t)out->len;
		uint32_t size = remain < 4096 ? remain : 4096;

		fz_try(ctx)
		{
			range.offset = offset[i];
			range.length = offset[i + 1] - offset[i];
			rec = fz_open_range_filter(ctx, stm, &range, 1);

			if (compression == COMPRESSION_NONE)
				mobi_read_text_none(ctx, out, rec, size);
			else
				mobi_read_text_palmdoc(ctx, out, rec, size);
		}
		fz_always(ctx)
			fz_drop_stream(ctx, rec);
		fz_catch(ctx)
			fz_rethrow(ctx);
	}

	if (format == FORMAT_TEXT && out->len > 6)
	{
		if (!memcmp(out->data, "<html>", 6) || !memcmp(out->data, "<HTML>", 6))
			format = FORMAT_HTML;
	}

	if (text_encoding != TEXT_ENCODING_UTF8 || format == FORMAT_TEXT)
	{
		unsigned char *p;
		size_t j, z = fz_buffer_extract(ctx, out, &p);
		fz_resize_buffer(ctx, out, 0);
		if (format == FORMAT_TEXT)
			fz_append_string(ctx, out, "<html><head><style>body{white-space:pre-wrap}</style></head><body>");
		for (j = 0; j < z; ++j)
		{
			int c = p[j];
			if (format == FORMAT_TEXT && (c == '<' || c == '>' || c == '&'))
			{
				if (c == '<')
					fz_append_string(ctx, out, "&lt;");
				else if (c == '>')
					fz_append_string(ctx, out, "&gt;");
				else if (c == '&')
					fz_append_string(ctx, out, "&amp;");
			}
			else
			{
				switch (text_encoding)
				{
				case TEXT_ENCODING_UTF8:
					fz_append_byte(ctx, out, c);
					break;
				case TEXT_ENCODING_LATIN_1:
					fz_append_rune(ctx, out, c);
					break;
				case TEXT_ENCODING_1252:
					fz_append_rune(ctx, out, fz_unicode_from_windows_1252[c]);
					break;
				}
			}
		}
		if (format == FORMAT_TEXT)
			fz_append_string(ctx, out, "</body></html>");
		fz_free(ctx, p);
	}

	return record_count;
}

static void drop_tree_entry(fz_context *ctx, void *ent)
{
	fz_drop_buffer(ctx, ent);
}

/* ---- KF8/AZW3 support ------------------------------------------------
 *
 * KF8 stores the book as a sequence of XHTML "skeletons" (with empty
 * body placeholders) immediately followed by their "flow" content, and
 * appends any CSS flows at the end of the text stream.  MuPDF's HTML
 * parser expects a single well-formed document, so reassemble all
 * sections into one HTML document with the CSS placed in <style>.
 */

static int
kf8_match_ci(const unsigned char *p, const unsigned char *end, const char *needle)
{
	size_t n = strlen(needle);
	size_t i;
	if ((size_t)(end - p) < n)
		return 0;
	for (i = 0; i < n; ++i)
	{
		int c = p[i];
		if (c >= 'A' && c <= 'Z')
			c += 'a' - 'A';
		if (c != needle[i])
			return 0;
	}
	return 1;
}

static size_t
kf8_find_doc_start(const unsigned char *data, size_t len, size_t from)
{
	size_t i;
	for (i = from; i < len; ++i)
	{
		if (data[i] != '<')
			continue;
		if (i + 2 < len && data[i+1] == '?' &&
			kf8_match_ci(data + i, data + len, "<?xml"))
			return i;
		if (i + 9 <= len && data[i+1] == '!' &&
			kf8_match_ci(data + i, data + len, "<!doctype"))
			return i;
		if (i + 5 <= len && kf8_match_ci(data + i, data + len, "<html"))
			return i;
	}
	return len;
}

/* Returns the index of the '<' of the closing tag, or len if not found. */
static size_t
kf8_find_close_tag(const unsigned char *data, size_t len, size_t from, const char *tag)
{
	size_t tlen = strlen(tag);
	size_t i;
	for (i = from; i + 2 + tlen <= len; ++i)
	{
		if (data[i] == '<' && data[i+1] == '/' &&
			kf8_match_ci(data + i + 2, data + len, tag))
		{
			size_t j = i + 2 + tlen;
			while (j < len && (data[j] == ' ' || data[j] == '\t' ||
				data[j] == '\n' || data[j] == '\r'))
				++j;
			if (j < len && data[j] == '>')
				return i;
		}
	}
	return len;
}

/* Returns the offset just past the '>' of an opening tag, or 0. */
static size_t
kf8_find_open_tag_end(const unsigned char *data, size_t len, size_t from, const char *tag)
{
	size_t tlen = strlen(tag);
	size_t i;
	for (i = from; i + 1 + tlen <= len; ++i)
	{
		if (data[i] == '<' && kf8_match_ci(data + i + 1, data + len, tag))
		{
			size_t j = i + 1 + tlen;
			unsigned char c = j < len ? data[j] : 0;
			if (c == '>' || c == ' ' || c == '\t' || c == '\n' ||
				c == '\r' || c == '/')
			{
				while (j < len && data[j] != '>')
					++j;
				if (j < len)
					return j + 1;
			}
		}
	}
	return 0;
}

/* Heuristic to locate the start of trailing CSS flows after HTML content. */
static size_t
kf8_find_css_start(const unsigned char *data, size_t len)
{
	size_t i = 0;
	while (i < len)
	{
		size_t line_start = i;
		size_t line_end = i;
		size_t s;
		while (line_end < len && data[line_end] != '\n' && data[line_end] != '\r')
			++line_end;
		s = line_start;
		while (s < line_end && (data[s] == ' ' || data[s] == '\t'))
			++s;
		if (s < line_end && data[s] != '<')
		{
			int valid = 1, saw_brace = 0, saw_char = 0;
			size_t k = s;
			while (k < line_end)
			{
				unsigned char c = data[k];
				if (c == '{')
				{
					saw_brace = 1;
					break;
				}
				if (c == '<' || c == '}' || c >= 128)
				{
					valid = 0;
					break;
				}
				if (c > 32)
					saw_char = 1;
				++k;
			}
			if (valid && saw_brace && saw_char)
				return line_start;
		}
		i = (line_end < len) ? line_end + 1 : len;
	}
	return len;
}

static fz_buffer *
kf8_rebuild_html(fz_context *ctx, fz_buffer *raw, const char *fallback_title)
{
	unsigned char *data = raw->data;
	size_t len = raw->len;
	size_t pos;
	fz_buffer *body = NULL, *css = NULL, *out = NULL;
	const unsigned char *title = NULL;
	size_t title_len = 0;
	int first_title = 1;

	fz_var(body);
	fz_var(css);
	fz_var(out);

	fz_try(ctx)
	{
		body = fz_new_buffer(ctx, len + 1024);
		css = fz_new_buffer(ctx, 1024);

		pos = kf8_find_doc_start(data, len, 0);
		if (pos >= len)
		{
			/* Not in the expected skeleton/flow layout; pass through. */
			fz_append_data(ctx, body, data, len);
		}

		while (pos < len)
		{
			size_t skel = pos;
			size_t skel_end, next, flow_start, flow_end;
			size_t body_open_end = 0, body_close;
			size_t body_inner_start, body_inner_end, insert_at;
			size_t close_html = kf8_find_close_tag(data, len, skel, "html");

			if (close_html >= len)
				break; /* malformed */
			{
				size_t j = close_html + 2 + 4;
				while (j < len && data[j] != '>')
					++j;
				skel_end = (j < len) ? j + 1 : len;
			}

			next = kf8_find_doc_start(data, len, skel_end);
			flow_start = skel_end;
			flow_end = next;

			if (first_title)
			{
				size_t tstart;
				first_title = 0;
				tstart = kf8_find_open_tag_end(data, skel_end, skel, "title");
				if (tstart)
				{
					size_t tclose = kf8_find_close_tag(data, skel_end, tstart, "title");
					if (tclose > tstart && tclose <= skel_end)
					{
						title = data + tstart;
						title_len = tclose - tstart;
					}
				}
			}

			/* The last section may have CSS flows appended after its HTML flow. */
			if (next >= len)
			{
				size_t cs = kf8_find_css_start(data + flow_start, flow_end - flow_start);
				if (cs < flow_end - flow_start)
				{
					fz_append_data(ctx, css, data + flow_start + cs, flow_end - flow_start - cs);
					flow_end = flow_start + cs;
				}
			}

			/* Extract the skeleton body contents. */
			body_open_end = kf8_find_open_tag_end(data, skel_end, skel, "body");
			if (body_open_end)
			{
				body_close = kf8_find_close_tag(data, skel_end, body_open_end, "body");
				if (body_close < skel_end)
				{
					body_inner_start = body_open_end;
					body_inner_end = body_close;
				}
				else
				{
					body_inner_start = body_open_end;
					body_inner_end = skel_end;
				}
			}
			else
			{
				body_inner_start = skel_end;
				body_inner_end = skel_end;
			}

			/* Insert the flow just before the final closing tag of the body
			 * skeleton (e.g. inside a wrapper div), or directly into body. */
			insert_at = body_inner_end;
			if (body_inner_end > body_inner_start)
			{
				size_t k = body_inner_end;
				while (k > body_inner_start + 1)
				{
					--k;
					if (data[k] == '<' && k + 1 < body_inner_end && data[k+1] == '/')
					{
						insert_at = k;
						break;
					}
				}
			}

			if (insert_at > body_inner_start)
				fz_append_data(ctx, body, data + body_inner_start, insert_at - body_inner_start);
			if (flow_end > flow_start)
			{
				fz_append_byte(ctx, body, '\n');
				fz_append_data(ctx, body, data + flow_start, flow_end - flow_start);
				fz_append_byte(ctx, body, '\n');
			}
			if (body_inner_end > insert_at)
				fz_append_data(ctx, body, data + insert_at, body_inner_end - insert_at);

			pos = next;
		}

		out = fz_new_buffer(ctx, body->len + css->len + 256);
		fz_append_string(ctx, out, "<html><head><meta charset=\"utf-8\"/>");
		fz_append_string(ctx, out, "<title>");
		if (title && title_len)
			fz_append_data(ctx, out, title, title_len);
		else if (fallback_title && fallback_title[0])
		{
			const char *p = fallback_title;
			while (*p)
			{
				switch (*p)
				{
				case '&': fz_append_string(ctx, out, "&amp;"); break;
				case '<': fz_append_string(ctx, out, "&lt;"); break;
				case '>': fz_append_string(ctx, out, "&gt;"); break;
				default: fz_append_byte(ctx, out, (unsigned char)*p); break;
				}
				++p;
			}
		}
		else
			fz_append_string(ctx, out, "MOBI");
		fz_append_string(ctx, out, "</title><style>\n");
		if (css->len)
			fz_append_data(ctx, out, css->data, css->len);
		fz_append_string(ctx, out, "\n</style></head><body>\n");
		if (body->len)
			fz_append_data(ctx, out, body->data, body->len);
		fz_append_string(ctx, out, "\n</body></html>\n");
	}
	fz_always(ctx)
	{
		fz_drop_buffer(ctx, body);
		fz_drop_buffer(ctx, css);
	}
	fz_catch(ctx)
	{
		fz_drop_buffer(ctx, out);
		fz_rethrow(ctx);
	}

	return out;
}


static size_t
mobi_find_ci(const unsigned char *data, size_t len, size_t from, const char *needle)
{
	size_t n = strlen(needle);
	size_t i;
	if (from > len)
		return len;
	if (n == 0)
		return from;
	for (i = from; i + n <= len; ++i)
		if (kf8_match_ci(data + i, data + len, needle))
			return i;
	return len;
}

static size_t
mobi_find_tag_end(const unsigned char *data, size_t len, size_t start)
{
	size_t i = start + 1;
	int quote = 0;
	while (i < len)
	{
		unsigned char c = data[i++];
		if (quote)
		{
			if (c == quote)
				quote = 0;
		}
		else if (c == '"' || c == '\'')
			quote = c;
		else if (c == '>')
			return i;
	}
	return len;
}

static int
mobi_get_tag_name(const unsigned char *data, size_t tag_start, size_t tag_end,
	char *name, size_t namesz, int *closing)
{
	size_t i = tag_start + 1;
	size_t n = 0;
	int close = 0;
	if (i >= tag_end)
		return 0;
	if (data[i] == '/')
	{
		close = 1;
		++i;
	}
	while (i < tag_end && (isalnum(data[i]) || data[i] == ':' || data[i] == '-' || data[i] == '_'))
	{
		if (n + 1 < namesz)
			name[n++] = (char)fz_tolower(data[i]);
		++i;
	}
	name[n] = 0;
	if (closing)
		*closing = close;
	return n != 0;
}

static int
mobi_name_eq(const unsigned char *name, size_t n, const char *want)
{
	size_t i;
	size_t wl = strlen(want);
	if (n != wl)
		return 0;
	for (i = 0; i < n; ++i)
		if (fz_tolower(name[i]) != fz_tolower((unsigned char)want[i]))
			return 0;
	return 1;
}

/* Extract an attribute value from a tag; returns 1 if found. */
static int
mobi_tag_get_attr(const unsigned char *data, size_t tag_start, size_t tag_end,
	const char *want, char *val, size_t valsz)
{
	size_t i = tag_start + 1;
	int closing = 0;
	(void)closing;
	if (i < tag_end && data[i] == '/')
		++i;
	while (i < tag_end && !isspace(data[i]) && data[i] != '>' && data[i] != '/')
		++i;
	while (i < tag_end)
	{
		size_t ns, ne, vs, ve, n;
		unsigned char c;
		while (i < tag_end && (isspace(data[i]) || data[i] == '/'))
			++i;
		if (i >= tag_end || data[i] == '>')
			break;
		ns = i;
		while (i < tag_end && !isspace(data[i]) && data[i] != '=' && data[i] != '>' && data[i] != '/')
			++i;
		ne = i;
		while (i < tag_end && isspace(data[i]))
			++i;
		if (i >= tag_end || data[i] != '=')
			continue;
		++i;
		while (i < tag_end && isspace(data[i]))
			++i;
		if (i >= tag_end)
			break;
		c = data[i];
		if (c == '"' || c == '\'')
		{
			++i;
			vs = i;
			while (i < tag_end && data[i] != c)
				++i;
			ve = i;
			if (i < tag_end)
				++i;
		}
		else
		{
			vs = i;
			while (i < tag_end && !isspace(data[i]) && data[i] != '>' && data[i] != '/')
				++i;
			ve = i;
		}
		if (mobi_name_eq(data + ns, ne - ns, want))
		{
			n = ve - vs;
			if (n >= valsz)
				n = valsz - 1;
			memcpy(val, data + vs, n);
			val[n] = 0;
			return 1;
		}
	}
	return 0;
}

static int
mobi_tag_get_uint_attr(const unsigned char *data, size_t tag_start, size_t tag_end,
	const char *name, uint32_t *out)
{
	char val[32];
	char *end = NULL;
	unsigned long v;
	if (!mobi_tag_get_attr(data, tag_start, tag_end, name, val, sizeof val))
		return 0;
	v = strtoul(val, &end, 10);
	if (end == val)
		return 0;
	*out = (uint32_t)v;
	return 1;
}

static char *
mobi_html_extract_text(fz_context *ctx, const unsigned char *data, size_t start, size_t end)
{
	fz_buffer *buf = NULL;
	char *text = NULL;
	fz_var(buf);
	fz_var(text);
	fz_try(ctx)
	{
		size_t i = start;
		size_t s, e, n;
		unsigned char *p;
		buf = fz_new_buffer(ctx, 128);
		while (i < end)
		{
			unsigned char c = data[i];
			if (c == '<')
			{
				size_t j = i + 1;
				while (j < end && data[j] != '>')
					++j;
				if (j >= end)
					break;
				i = j + 1;
			}
			else if (c == '&')
			{
				size_t j = i + 1;
				while (j < end && data[j] != ';' && j - i < 32)
					++j;
				if (j < end && data[j] == ';' && j - i >= 2)
				{
					char ent[40];
					int ch = 0;
					size_t elen = j - i + 1;
					if (elen < sizeof ent)
					{
						size_t nent;
						memcpy(ent, data + i, elen);
						ent[elen] = 0;
						nent = xml_parse_entity(&ch, ent);
						if (nent == elen)
						{
							fz_append_rune(ctx, buf, ch);
							i = j + 1;
							continue;
						}
					}
				}
				fz_append_byte(ctx, buf, c);
				++i;
			}
			else
			{
				fz_append_byte(ctx, buf, c);
				++i;
			}
		}
		fz_terminate_buffer(ctx, buf);
		p = buf->data;
		n = buf->len;
		s = 0;
		e = n;
		while (s < e && isspace(p[s]))
			++s;
		while (e > s && isspace(p[e - 1]))
			--e;
		text = fz_malloc(ctx, e - s + 1);
		memcpy(text, p + s, e - s);
		text[e - s] = 0;
	}
	fz_always(ctx)
		fz_drop_buffer(ctx, buf);
	fz_catch(ctx)
	{
		fz_free(ctx, text);
		fz_rethrow(ctx);
	}
	return text;
}

typedef struct
{
	uint32_t filepos;
	int depth;
	char *title;
} mobi_toc_entry;

typedef struct
{
	mobi_toc_entry *items;
	int len;
	int cap;
} mobi_toc_list;

static void
mobi_toc_free(fz_context *ctx, mobi_toc_list *toc)
{
	int i;
	for (i = 0; i < toc->len; ++i)
		fz_free(ctx, toc->items[i].title);
	fz_free(ctx, toc->items);
	toc->items = NULL;
	toc->len = toc->cap = 0;
}

static void
mobi_toc_append(fz_context *ctx, mobi_toc_list *toc, uint32_t fp, int depth, char *title)
{
	if (toc->len == toc->cap)
	{
		int newcap = toc->cap ? toc->cap * 2 : 16;
		toc->items = fz_realloc_array(ctx, toc->items, newcap, mobi_toc_entry);
		toc->cap = newcap;
	}
	toc->items[toc->len].filepos = fp;
	toc->items[toc->len].depth = depth;
	toc->items[toc->len].title = title;
	++toc->len;
}

static void
mobi_toc_add(fz_context *ctx, mobi_toc_list *toc, uint32_t fp, int depth, char *title)
{
	if (toc->len > 0 &&
		toc->items[toc->len - 1].filepos == fp &&
		toc->items[toc->len - 1].depth == depth)
	{
		size_t old = strlen(toc->items[toc->len - 1].title);
		size_t add = strlen(title);
		char *merged = fz_realloc(ctx, toc->items[toc->len - 1].title, old + add + 1);
		memcpy(merged + old, title, add + 1);
		toc->items[toc->len - 1].title = merged;
		fz_free(ctx, title);
		return;
	}
	mobi_toc_append(ctx, toc, fp, depth, title);
}

static int
mobi_toc_container(const char *name)
{
	return !strcmp(name, "blockquote") || !strcmp(name, "ul") ||
		!strcmp(name, "ol") || !strcmp(name, "dl");
}

static void
mobi_parse_toc_entries(fz_context *ctx, const unsigned char *data, size_t len,
	size_t scan_start, size_t scan_end, mobi_toc_list *toc)
{
	size_t i = scan_start;
	int depth = 0;
	while (i < scan_end)
	{
		size_t tag_end;
		char name[32];
		int closing = 0;
		if (data[i] != '<')
		{
			++i;
			continue;
		}
		if (i + 3 < scan_end && data[i + 1] == '!' && data[i + 2] == '-' && data[i + 3] == '-')
		{
			size_t j = mobi_find_ci(data, scan_end, i + 4, "-->");
			if (j >= scan_end)
				break;
			i = j + 3;
			continue;
		}
		tag_end = mobi_find_tag_end(data, scan_end, i);
		if (tag_end <= i)
			break;
		if (mobi_get_tag_name(data, i, tag_end, name, sizeof name, &closing))
		{
			int self_close = 0;
			size_t k = tag_end;
			while (k > i + 1 && isspace(data[k - 2]))
				--k;
			if (k > i + 1 && data[k - 2] == '/')
				self_close = 1;
			if (!closing && !self_close && mobi_toc_container(name))
				++depth;
			else if (closing && mobi_toc_container(name))
			{
				if (depth > 0)
					--depth;
			}
			if (!closing && !strcmp(name, "a"))
			{
				uint32_t fp;
				if (mobi_tag_get_uint_attr(data, i, tag_end, "filepos", &fp) &&
					fp < len)
				{
					size_t close = mobi_find_ci(data, scan_end, tag_end, "</a");
					if (close < scan_end)
					{
						size_t close_end = mobi_find_tag_end(data, scan_end, close);
						if (close_end > close && close_end <= scan_end)
						{
							char *title = mobi_html_extract_text(ctx, data, tag_end, close);
							if (title && title[0])
								mobi_toc_add(ctx, toc, fp, depth, title);
							else
								fz_free(ctx, title);
							i = close_end;
							continue;
						}
					}
				}
			}
		}
		i = tag_end;
	}
}

static size_t
mobi_find_toc_start(const unsigned char *data, size_t len)
{
	size_t g = mobi_find_ci(data, len, 0, "<guide");
	if (g < len)
	{
		size_t gend = mobi_find_ci(data, len, g, "</guide");
		size_t i;
		if (gend >= len)
			gend = len;
		i = g + 6;
		while (i < gend)
		{
			size_t r = mobi_find_ci(data, gend, i, "<reference");
			size_t re;
			char val[64];
			if (r >= gend)
				break;
			re = mobi_find_tag_end(data, len, r);
			if (re <= r)
				break;
			if (mobi_tag_get_attr(data, r, re, "type", val, sizeof val) &&
				!fz_strcasecmp(val, "toc"))
			{
				uint32_t fp;
				if (mobi_tag_get_uint_attr(data, r, re, "filepos", &fp) && fp < len)
					return fp;
			}
			i = re;
		}
	}
	return len;
}

/* Locate title text in the book body, skipping markup. Used to fix up
 * guide references whose filepos points at an enclosing heading. */
static size_t
mobi_find_text_offset(const unsigned char *data, size_t len, size_t from, const char *title)
{
	size_t tlen = strlen(title);
	size_t i = from;
	if (tlen == 0 || from >= len)
		return len;
	while (i + tlen <= len)
	{
		if (data[i] == '<')
		{
			size_t te = mobi_find_tag_end(data, len, i);
			if (te <= i)
				break;
			i = te;
			continue;
		}
		if (data[i] == (unsigned char)title[0] && memcmp(data + i, title, tlen) == 0)
			return i;
		++i;
	}
	return len;
}

/* Some converters put the complete table of contents in the <guide> as a
 * list of <reference title="..." type="text" filepos="..."> entries instead
 * of an HTML TOC page with <a filepos="..."> links. Use those as a fallback. */
static void
mobi_parse_guide_entries(fz_context *ctx, const unsigned char *data, size_t len, mobi_toc_list *toc)
{
	size_t g = mobi_find_ci(data, len, 0, "<guide");
	size_t gend, i;
	uint32_t prev_fp = 0;
	uint32_t last_fp = 0;
	int have_prev = 0;

	if (g >= len)
		return;
	gend = mobi_find_ci(data, len, g, "</guide");
	if (gend >= len)
		gend = len;
	i = g + 6;
	while (i < gend)
	{
		size_t r = mobi_find_ci(data, gend, i, "<reference");
		size_t re;
		char title[512];
		uint32_t fp;
		if (r >= gend)
			break;
		re = mobi_find_tag_end(data, len, r);
		if (re <= r)
			break;
		if (mobi_tag_get_attr(data, r, re, "title", title, sizeof title) &&
			mobi_tag_get_uint_attr(data, r, re, "filepos", &fp) &&
			fp < len && title[0])
		{
			uint32_t target = fp;
			/* Consecutive entries sharing a filepos (typically the first
			 * subsection under a heading) point at the parent heading. Find
			 * the actual heading text after the previous entry. */
			if (have_prev && fp == prev_fp && last_fp + 1 < len)
			{
				size_t found = mobi_find_text_offset(data, len, last_fp + 1, title);
				if (found < len)
					target = (uint32_t)found;
			}
			mobi_toc_append(ctx, toc, target, 0, fz_strdup(ctx, title));
			last_fp = target;
			prev_fp = fp;
			have_prev = 1;
		}
		i = re;
	}
}

static void
mobi_append_escaped(fz_context *ctx, fz_buffer *out, const char *s)
{
	for (; *s; ++s)
	{
		switch (*s)
		{
		case '&': fz_append_string(ctx, out, "&amp;"); break;
		case '<': fz_append_string(ctx, out, "&lt;"); break;
		case '>': fz_append_string(ctx, out, "&gt;"); break;
		case '"': fz_append_string(ctx, out, "&quot;"); break;
		default: fz_append_byte(ctx, out, (unsigned char)*s); break;
		}
	}
}

static fz_buffer *
mobi_rewrite_mobi6_html(fz_context *ctx, fz_buffer *in, mobi_toc_list *toc, const char *title)
{
	const unsigned char *data = in->data;
	size_t len = in->len;
	uint32_t *targets = NULL;
	int ntargets = 0;
	int nt = 0;
	int i;
	int has_title;
	fz_buffer *out = NULL;

	fz_var(targets);
	fz_var(out);

	fz_try(ctx)
	{
		size_t pos = 0;
		int ti = 0;
		int title_done = 0;
		if (toc->len > 0)
		{
			targets = fz_malloc_array(ctx, toc->len, uint32_t);
			for (i = 0; i < toc->len; ++i)
				targets[ntargets++] = toc->items[i].filepos;
			/* insertion sort + dedupe */
			for (i = 1; i < ntargets; ++i)
			{
				uint32_t v = targets[i];
				int j = i - 1;
				while (j >= 0 && targets[j] > v)
				{
					targets[j + 1] = targets[j];
					--j;
				}
				targets[j + 1] = v;
			}
			nt = 0;
			for (i = 0; i < ntargets; ++i)
				if (nt == 0 || targets[nt - 1] != targets[i])
					targets[nt++] = targets[i];
		}
		has_title = mobi_find_ci(data, len, 0, "<title") < len;
		out = fz_new_buffer(ctx, len + 4096);

		while (pos <= len)
		{
			while (ti < nt && targets[ti] <= pos)
			{
				uint32_t fp = targets[ti++];
				int injected = 0;
				if (pos < len && data[pos] == '<' && pos + 1 < len &&
					data[pos + 1] != '/' && data[pos + 1] != '!' && data[pos + 1] != '?')
				{
					size_t te = mobi_find_tag_end(data, len, pos);
					if (te > pos)
					{
						char dummy[8];
						if (!mobi_tag_get_attr(data, pos, te, "id", dummy, sizeof dummy))
						{
							size_t at = te - 1;
							if (at > pos && data[at - 1] == '/')
								--at;
							fz_append_data(ctx, out, data + pos, at - pos);
							fz_append_string(ctx, out, " id=\"filepos");
							fz_append_printf(ctx, out, "%u", fp);
							fz_append_byte(ctx, out, '"');
							fz_append_data(ctx, out, data + at, te - at);
							pos = te;
							injected = 1;
						}
					}
				}
				if (!injected)
				{
					fz_append_string(ctx, out, "<a id=\"filepos");
					fz_append_printf(ctx, out, "%u", fp);
					fz_append_string(ctx, out, "\"></a>");
				}
			}
			if (pos >= len)
				break;
			if (data[pos] == '<')
			{
				size_t te = mobi_find_tag_end(data, len, pos);
				if (te > pos)
				{
					char name[32];
					int closing = 0;
					mobi_get_tag_name(data, pos, te, name, sizeof name, &closing);
					if (!closing && !title_done && !has_title &&
						title && title[0] && !strcmp(name, "head"))
					{
						fz_append_data(ctx, out, data + pos, te - pos);
						fz_append_string(ctx, out, "<title>");
						mobi_append_escaped(ctx, out, title);
						fz_append_string(ctx, out, "</title>");
						title_done = 1;
						pos = te;
						continue;
					}
					if (!closing && !strcmp(name, "a"))
					{
						uint32_t fp;
						if (mobi_tag_get_uint_attr(data, pos, te, "filepos", &fp))
						{
							size_t at = te - 1;
							if (at > pos && data[at - 1] == '/')
								--at;
							fz_append_data(ctx, out, data + pos, at - pos);
							fz_append_string(ctx, out, " href=\"#filepos");
							fz_append_printf(ctx, out, "%u", fp);
							fz_append_byte(ctx, out, '"');
							fz_append_data(ctx, out, data + at, te - at);
							pos = te;
							continue;
						}
					}
					fz_append_data(ctx, out, data + pos, te - pos);
					pos = te;
					continue;
				}
			}
			{
				size_t next = pos;
				while (next < len && data[next] != '<')
					++next;
				if (ti < nt && targets[ti] > pos && targets[ti] < next)
					next = targets[ti];
				if (next == pos)
				{
					fz_append_byte(ctx, out, data[pos]);
					++pos;
				}
				else
				{
					fz_append_data(ctx, out, data + pos, next - pos);
					pos = next;
				}
			}
		}
	}
	fz_always(ctx)
	{
		fz_free(ctx, targets);
	}
	fz_catch(ctx)
	{
		fz_drop_buffer(ctx, out);
		fz_rethrow(ctx);
	}
	return out;
}

static fz_outline *
mobi_build_outline_from_toc(fz_context *ctx, mobi_toc_list *toc)
{
	fz_outline *head = NULL;
	fz_outline **root_tail = &head;
	fz_outline *stack[32];
	fz_outline **child_tail[32];
	int stack_depth[32];
	int sp = 0;
	int i;

	fz_var(head);
	fz_try(ctx)
	{
		for (i = 0; i < toc->len; ++i)
		{
			mobi_toc_entry *e = &toc->items[i];
			fz_outline *node;
			char uri[64];
			while (sp > 0 && stack_depth[sp - 1] >= e->depth)
				--sp;
			node = fz_new_outline(ctx);
			node->title = Memento_label(fz_strdup(ctx, e->title), "mobi_toc_title");
			fz_snprintf(uri, sizeof uri, "#filepos%u", e->filepos);
			node->uri = Memento_label(fz_strdup(ctx, uri), "mobi_toc_uri");
			node->page = fz_make_location(-1, -1);
			node->is_open = 1;
			if (sp == 0)
			{
				*root_tail = node;
				root_tail = &node->next;
			}
			else
			{
				*child_tail[sp - 1] = node;
				child_tail[sp - 1] = &node->next;
			}
			if (sp < 32)
			{
				stack[sp] = node;
				stack_depth[sp] = e->depth;
				child_tail[sp] = &node->down;
				++sp;
			}
		}
	}
	fz_catch(ctx)
	{
		fz_drop_outline(ctx, head);
		fz_rethrow(ctx);
	}
	return head;
}

static fz_buffer *
mobi_fix_mobi6_html(fz_context *ctx, fz_buffer *in, const char *title, fz_outline **outline_out)
{
	mobi_toc_list toc = { NULL, 0, 0 };
	fz_buffer *out = NULL;
	fz_outline *outline = NULL;
	const unsigned char *data = in->data;
	size_t len = in->len;

	fz_var(out);
	fz_var(outline);
	if (outline_out)
		*outline_out = NULL;

	fz_try(ctx)
	{
		size_t start = mobi_find_toc_start(data, len);
		if (start < len)
		{
			size_t end = mobi_find_ci(data, len, start, "<mbp:pagebreak");
			if (end >= len)
				end = len;
			mobi_parse_toc_entries(ctx, data, len, start, end, &toc);
		}
		if (toc.len == 0)
			mobi_parse_toc_entries(ctx, data, len, 0, len, &toc);
		if (toc.len == 0)
			mobi_parse_guide_entries(ctx, data, len, &toc);
		out = mobi_rewrite_mobi6_html(ctx, in, &toc, title);
		outline = mobi_build_outline_from_toc(ctx, &toc);
	}
	fz_always(ctx)
	{
		mobi_toc_free(ctx, &toc);
	}
	fz_catch(ctx)
	{
		fz_drop_buffer(ctx, out);
		fz_drop_outline(ctx, outline);
		fz_rethrow(ctx);
	}

	if (outline_out)
		*outline_out = outline;
	else
		fz_drop_outline(ctx, outline);
	return out;
}

static uint32_t
mobi_be32(const unsigned char *p)
{
	return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
		((uint32_t)p[2] << 8) | (uint32_t)p[3];
}

static char *
mobi_copy_string(fz_context *ctx, const unsigned char *p, size_t n)
{
	char *s;
	size_t i, j;
	while (n > 0 && (p[n - 1] == 0 || p[n - 1] == ' ' || p[n - 1] == '\r' || p[n - 1] == '\n'))
		--n;
	for (i = 0; i < n; ++i)
		if (p[i] == 0)
		{
			n = i;
			break;
		}
	if (n == 0)
		return NULL;
	s = fz_malloc(ctx, n + 1);
	for (i = 0, j = 0; i < n; ++i)
		if (p[i] >= 32 || p[i] >= 0x80)
			s[j++] = (char)p[i];
	s[j] = 0;
	if (j == 0)
	{
		fz_free(ctx, s);
		return NULL;
	}
	return s;
}

static char *
mobi_parse_metadata_title(fz_context *ctx, const unsigned char *rec, size_t len)
{
	uint32_t header_len, full_name_off, full_name_len;
	uint32_t exth_off, exth_len, exth_count, pos, end, i;
	char *title = NULL;
	if (len < 16 + 0x4c || memcmp(rec + 16, "MOBI", 4) != 0)
		return NULL;
	header_len = mobi_be32(rec + 20);
	full_name_off = mobi_be32(rec + 16 + 0x44);
	full_name_len = mobi_be32(rec + 16 + 0x48);

	/* Prefer the updated title from EXTH (503) when present. */
	if (header_len >= 0x74)
	{
		exth_off = 16 + header_len;
		if ((size_t)exth_off + 12 <= len && memcmp(rec + exth_off, "EXTH", 4) == 0)
		{
			exth_len = mobi_be32(rec + exth_off + 4);
			exth_count = mobi_be32(rec + exth_off + 8);
			pos = exth_off + 12;
			end = exth_off + exth_len;
			if (end > len)
				end = (uint32_t)len;
			for (i = 0; i < exth_count && pos + 8 <= end; ++i)
			{
				uint32_t type = mobi_be32(rec + pos);
				uint32_t rlen = mobi_be32(rec + pos + 4);
				if (rlen < 8 || pos + rlen > end)
					break;
				if (type == 503 && rlen > 8)
				{
					title = mobi_copy_string(ctx, rec + pos + 8, rlen - 8);
					if (title)
						return title;
				}
				pos += rlen;
			}
		}
	}

	if (full_name_len > 0 && (size_t)full_name_off + full_name_len <= len)
		title = mobi_copy_string(ctx, rec + full_name_off, full_name_len);
	return title;
}

fz_archive *
fz_extract_html_from_mobi(fz_context *ctx, fz_buffer *mobi, fz_outline **outline_out)
{
	fz_stream *stm = NULL;
	char *book_title = NULL;
	fz_outline *outline = NULL;
	fz_buffer *buffer = NULL;
	fz_tree *tree = NULL;
	uint32_t *offsets = NULL;
	char buf[32];
	uint32_t i, k, extra;
	uint32_t recindex;
	uint32_t minoffset, maxoffset;
	int format = FORMAT_TEXT;
	int mobi_type = MOBI_TYPE_MOBIPOCKET;
	uint32_t mobi_version = 0;
	size_t n;

	// https://wiki.mobileread.com/wiki/PalmDOC

	fz_var(stm);
	fz_var(buffer);
	fz_var(offsets);
	fz_var(tree);
	fz_var(book_title);
	fz_var(outline);
	if (outline_out)
		*outline_out = NULL;

	fz_try(ctx)
	{
		stm = fz_open_buffer(ctx, mobi);

		skip_bytes(ctx, stm, 32); // database name
		skip_bytes(ctx, stm, 28); // database attributes, version, dates, etc

		n = fz_read(ctx, stm, (unsigned char *)buf, 8); // database type and creator
		buf[8] = 0;

		if (n == 8 && !memcmp(buf, "BOOKMOBI", 8))
			format = FORMAT_HTML;
		else if (n == 8 && !memcmp(buf, "TEXtREAd", 8))
			format = FORMAT_TEXT;
		else if (n != 8)
			fz_warn(ctx, "premature end in data");
		else
			fz_warn(ctx, "Unknown MOBI/PRC format: %s.", buf);

		skip_bytes(ctx, stm, 8); // database internal fields

		// record info list count
		n = fz_read_uint16(ctx, stm);

		minoffset = (uint32_t)(fz_tell(ctx, stm) + n * 2 * sizeof (uint32_t) - 1);
		maxoffset = (uint32_t)mobi->len;

		// record info list
		offsets = fz_malloc_array(ctx, n + 1, uint32_t);
		for (i = 0, k = 0; i < n; ++i)
		{
			uint32_t offset = fz_read_uint32(ctx, stm);
			if (offset <= minoffset)
				continue;
			if (offset >= maxoffset)
				continue;
			minoffset = offsets[k++] = offset;
			skip_bytes(ctx, stm, 4);
		}
		offsets[k] = (uint32_t)mobi->len;

		// adjust n in case some out of bound offsets were skipped
		n = k;
		if (n == 0)
			fz_throw(ctx, FZ_ERROR_FORMAT, "no mobi records to read");

		book_title = mobi_parse_metadata_title(ctx, mobi->data + offsets[0], offsets[1] - offsets[0]);

		// decompress text data
		buffer = fz_new_buffer(ctx, 128 << 10);
		extra = mobi_read_data(ctx, buffer, stm, offsets, (uint32_t)n, format, &mobi_type, &mobi_version);

		/* KF8 (AZW3) is identified by MOBI file version 8. Its text stream
		 * is a concatenation of skeleton XHTML documents, flows and CSS. */
		if (mobi_version >= 8 || mobi_type == MOBI_TYPE_KF8)
		{
			fz_buffer *rebuilt = NULL;
			fz_var(rebuilt);
			fz_try(ctx)
			{
				rebuilt = kf8_rebuild_html(ctx, buffer, book_title);
				fz_drop_buffer(ctx, buffer);
				buffer = rebuilt;
			}
			fz_catch(ctx)
			{
				fz_drop_buffer(ctx, rebuilt);
				fz_rethrow(ctx);
			}
		}
		else if (format == FORMAT_HTML)
		{
			fz_buffer *fixed = NULL;
			fz_var(fixed);
			fz_try(ctx)
			{
				fixed = mobi_fix_mobi6_html(ctx, buffer, book_title, &outline);
				fz_drop_buffer(ctx, buffer);
				buffer = fixed;
			}
			fz_catch(ctx)
			{
				fz_drop_buffer(ctx, fixed);
				fz_rethrow(ctx);
			}
			if (outline_out)
			{
				*outline_out = outline;
				outline = NULL;
			}
		}

		fz_terminate_buffer(ctx, buffer);

		tree = fz_tree_insert(ctx, tree, "index.html", buffer);
		buffer = NULL;

		// copy image data records into tree
		recindex = 1;
		for (i = extra; i < n; ++i)
		{
			uint32_t size = offsets[i+1] - offsets[i];
			if (size > 8)
			{
				unsigned char *data = mobi->data + offsets[i];
				if (fz_recognize_image_format(ctx, data))
				{
					buffer = fz_new_buffer_from_copied_data(ctx, data, size);
					fz_snprintf(buf, sizeof buf, "%05d", recindex);
					tree = fz_tree_insert(ctx, tree, buf, buffer);
					buffer = NULL;
					recindex++;
				}
			}
		}
	}
	fz_always(ctx)
	{
		fz_drop_stream(ctx, stm);
		fz_free(ctx, offsets);
		fz_free(ctx, book_title);
		fz_drop_outline(ctx, outline);
	}
	fz_catch(ctx)
	{
		fz_drop_buffer(ctx, buffer);
		fz_drop_tree(ctx, tree, drop_tree_entry);
		fz_rethrow(ctx);
	}

	return fz_new_tree_archive(ctx, tree);
}

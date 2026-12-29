// Copyright (C) 2023-2026 Artifex Software, Inc.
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

#include <limits.h>
#include <stdlib.h>

//#define DEBUG_OFFICE_TO_HTML

/* Defaults are all 0's. FIXME: Very subject to change. Possibly might be removed entirely. */
typedef struct
{
	int output_page_numbers;
	int output_sheet_names;
	int output_cell_markers;
	int output_cell_row_markers;
	int output_cell_names;
	int output_formatting;
	int output_filenames;
	int output_errors;
}
fz_office_to_html_opts;

typedef struct
{
	fz_office_to_html_opts opts;

	fz_output *out;

	int page;

	/* State for if we are parsing a sheet. */
	/* The last column label we have to send. */
	char *label;
	/* Columns are numbered from 1. */
	/* The column we are at. */
	int col_at;
	/* The column we last signalled. If this is 0, then we haven't
	 * even started a row yet. */
	int col_signalled;

	/* If we are currently processing a spreadsheet, store the current
	 * sheets name here. */
	const char *sheet_name;

	fz_list(char *, shared_strings);

	fz_list(char *, footnotes);

	/* Width of the text area in points, used to size images relative to
	 * the page so that they scale with the surrounding layout. */
	float content_width;
	/* Left edge of the text area in points, needed to convert a DOCX
	 * page-relative anchor offset into a content-relative one. */
	float content_left;

	char *title;

	/* Paragraph styles from word/styles.xml, used to resolve heading levels. */
	struct docx_style *styles;
	int styles_len;
} doc_info;

static char *make_absolute_path(fz_context *ctx, const char *abs, const char *rel);
static fz_xml *try_parse_xml_archive_entry(fz_context *ctx, fz_archive *arch, const char *filename, int preserve_white);

static void
doc_escape(fz_context *ctx, fz_output *output, const char *str_)
{
	const unsigned char *str = (const unsigned char *)str_;
	int c;

	if (!str)
		return;

	while ((c = *str++) != 0)
	{
		if (c == '&')
		{
			fz_write_string(ctx, output, "&amp;");
		}
		else if (c == '<')
		{
			fz_write_string(ctx, output, "&lt;");
		}
		else if (c == '>')
		{
			fz_write_string(ctx, output, "&gt;");
		}
		else
		{
			/* We get utf-8 in, just parrot it out again. */
			fz_write_byte(ctx, output, c);
		}
	}
}

static void
show_text(fz_context *ctx, fz_xml *top, doc_info *info)
{
	fz_xml *pos = top;
	fz_xml *next;

	while (pos)
	{
		doc_escape(ctx, info->out, fz_xml_text(pos));

		if (fz_xml_is_tag(pos, "lineBreak"))
		{
			fz_write_string(ctx, info->out, "\n");
		}
		else if (fz_xml_is_tag(pos, "tab"))
		{
			fz_write_string(ctx, info->out, "\t");
		}
		else if (fz_xml_is_tag(pos, "lastRenderedPageBreak"))
		{
			info->page++;
		}

		/* Always try to move down. */
		next = fz_xml_down(pos);
		if (next)
		{
			/* We can move down, easy! */
			pos = next;
			continue;
		}

		if (pos == top)
			break;

		/* We can't move down, try moving to next. */
		next = fz_xml_next(pos);
		if (next)
		{
			/* We can move to next, easy! */
			pos = next;
			continue;
		}

		/* If we can't go down, or next, pop up until we
		 * find somewhere we can go next from. */
		while (1)
		{
			/* OK. So move up. */
			pos = fz_xml_up(pos);
			/* Check for hitting the top. */
			if (pos == top)
				pos = NULL;
			if (pos == NULL)
				break;
			/* We've returned to a node. See if it's a 'p'. */
			if (fz_xml_is_tag(pos, "p"))
			{
				fz_write_string(ctx, info->out, "\n");
			}
			next = fz_xml_next(pos);
			if (next)
			{
				pos = next;
				break;
			}
		}
	}
}

static void
show_footnote(fz_context *ctx, fz_xml *v, doc_info *info)
{
	int n = fz_atoi(fz_xml_att(v, "w:id"));

	if (n < 0 || n >= info->footnotes_len)
		return;

	if (info->footnotes[n] == NULL ||
		info->footnotes[n][0] == 0)
		return;

	/* Then send the strings. */
	doc_escape(ctx, info->out, info->footnotes[n]);
}

static void show_image(fz_context *ctx, fz_xml *drawing, fz_xml *image, fz_xml *rels, const char *file, doc_info *info);

/* Map a DOCX w:jc value or a PPTX algn value to an inline CSS fragment. */
static const char *
paragraph_align_css(const char *val)
{
	if (val == NULL)
		return NULL;
	if (!strcmp(val, "center") || !strcmp(val, "ctr"))
		return "text-align:center;";
	if (!strcmp(val, "right") || !strcmp(val, "end") || !strcmp(val, "r"))
		return "text-align:right;";
	if (!strcmp(val, "both") || !strcmp(val, "justify") ||
		!strcmp(val, "distribute") || !strcmp(val, "dist") || !strcmp(val, "just"))
		return "text-align:justify;";
	return NULL;
}

typedef struct docx_style
{
	char *id;
	char *name;
	char *based_on;
	int outline_lvl; /* -1 if not specified in the style */
} docx_style;

static const char *
docx_att(fz_xml *node, const char *prefixed, const char *bare)
{
	const char *val = fz_xml_att(node, prefixed);
	if (val == NULL && bare)
		val = fz_xml_att(node, bare);
	return val;
}

static void
docx_free_styles(fz_context *ctx, doc_info *info)
{
	int i;
	for (i = 0; i < info->styles_len; ++i)
	{
		fz_free(ctx, info->styles[i].id);
		fz_free(ctx, info->styles[i].name);
		fz_free(ctx, info->styles[i].based_on);
	}
	fz_free(ctx, info->styles);
	info->styles = NULL;
	info->styles_len = 0;
}

/* Match "heading 1".."heading 9", "heading1".."heading9", and the
 * localized Chinese equivalents "标题 1".."标题 9". */
static int
docx_style_name_heading(const char *val)
{
	const char *p = val;
	int n;

	if (p == NULL)
		return 0;

	while (*p == ' ' || *p == '\t')
		++p;

	if (fz_strncasecmp(p, "heading", 7) == 0)
		p += 7;
	else if (memcmp(p, "\xe6\xa0\x87\xe9\xa2\x98", 6) == 0)
		p += 6;
	else
		return 0;

	while (*p == ' ' || *p == '\t')
		++p;

	n = *p - '0';
	if (n >= 1 && n <= 9 && p[1] == 0)
		return n;

	return 0;
}

static void
docx_add_style(fz_context *ctx, doc_info *info, const char *id,
	const char *name, const char *based_on, int outline_lvl)
{
	docx_style *style;

	info->styles = fz_realloc_array(ctx, info->styles, info->styles_len + 1, docx_style);
	style = &info->styles[info->styles_len];
	memset(style, 0, sizeof(*style));
	style->outline_lvl = outline_lvl;
	info->styles_len++;

	style->id = fz_strdup(ctx, id);
	style->name = name ? fz_strdup(ctx, name) : NULL;
	style->based_on = based_on ? fz_strdup(ctx, based_on) : NULL;
}

/* Load paragraph style definitions so heading detection does not depend on
 * style IDs being named "Heading1". Word commonly stores headings as
 * styleId="1", "2", ... with the actual name/outline level in styles.xml. */
static void
load_docx_styles(fz_context *ctx, fz_archive *arch, fz_xml *rels,
	const char *file, doc_info *info)
{
	char *resolved = NULL;
	fz_xml *xml = NULL;
	fz_xml *pos = NULL;
	const char *target = NULL;

	docx_free_styles(ctx, info);

	fz_var(xml);
	fz_var(resolved);

	fz_try(ctx)
	{
		if (rels)
		{
			pos = fz_xml_find_dfs(rels, "Relationship", "Type",
				"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles");
			if (pos == NULL)
				pos = fz_xml_find_dfs(rels, "Relationship", "Type",
					"http://schemas.openxmlformats.org/officeDocument/2006/relationships/style");
			if (pos)
				target = fz_xml_att(pos, "Target");
		}

		if (target)
			resolved = make_absolute_path(ctx, file, target);
		else
			resolved = make_absolute_path(ctx, file, "styles.xml");

		xml = try_parse_xml_archive_entry(ctx, arch, resolved, 1);
		if (xml == NULL)
			break;

		pos = fz_xml_find_dfs(xml, "style", NULL, NULL);
		while (pos)
		{
			const char *type = docx_att(pos, "w:type", "type");
			const char *id = docx_att(pos, "w:styleId", "styleId");

			if (id && (type == NULL || !strcmp(type, "paragraph")))
			{
				fz_xml *node;
				const char *name = NULL;
				const char *based_on = NULL;
				int outline_lvl = -1;

				node = fz_xml_find_down(pos, "name");
				if (node)
					name = docx_att(node, "w:val", "val");

				node = fz_xml_find_down(pos, "basedOn");
				if (node)
					based_on = docx_att(node, "w:val", "val");

				node = fz_xml_find_down(pos, "pPr");
				if (node)
				{
					node = fz_xml_find_down(node, "outlineLvl");
					if (node)
					{
						const char *val = docx_att(node, "w:val", "val");
						if (val)
							outline_lvl = fz_atoi(val);
					}
				}

				docx_add_style(ctx, info, id, name, based_on, outline_lvl);
			}

			pos = fz_xml_find_next_dfs(pos, "style", NULL, NULL);
		}
	}
	fz_always(ctx)
	{
		fz_drop_xml(ctx, xml);
		fz_free(ctx, resolved);
	}
	fz_catch(ctx)
	{
		fz_rethrow(ctx);
	}
}

static docx_style *
find_docx_style(doc_info *info, const char *id)
{
	int i;
	if (id == NULL)
		return NULL;
	for (i = 0; i < info->styles_len; ++i)
		if (info->styles[i].id && !strcmp(info->styles[i].id, id))
			return &info->styles[i];
	return NULL;
}

/* Resolve a paragraph style ID to a heading level (1..6), following the
 * basedOn chain. Explicit outlineLvl wins over the style name. */
static int
docx_style_heading_level(doc_info *info, const char *id)
{
	int guard = 0;
	while (id && id[0] && guard++ < 32)
	{
		docx_style *style = find_docx_style(info, id);
		int level;
		if (style == NULL)
			return docx_style_name_heading(id);
		if (style->outline_lvl >= 0)
		{
			if (style->outline_lvl < 6)
				return style->outline_lvl + 1;
			return 0; /* 9 = body text */
		}
		level = docx_style_name_heading(style->name);
		if (level >= 1 && level <= 6)
			return level;
		id = style->based_on;
	}
	return 0;
}

/* Determine the heading level of a DOCX w:p. A direct w:outlineLvl is the
 * most reliable source; otherwise resolve w:pStyle through styles.xml.
 * Returns 0 for body text, otherwise 1..6. */
static int
get_docx_heading_level(doc_info *info, fz_xml *p)
{
	fz_xml *pPr;
	fz_xml *node;
	const char *val;

	if (p == NULL)
		return 0;

	pPr = fz_xml_find_down(p, "pPr");
	if (pPr == NULL)
		return 0;

	node = fz_xml_find_down(pPr, "outlineLvl");
	if (node)
	{
		val = docx_att(node, "w:val", "val");
		if (val)
		{
			int level = fz_atoi(val);
			if (level >= 0 && level < 6)
				return level + 1;
			if (level >= 6 && level <= 9)
				return 0; /* explicit body text */
		}
	}

	node = fz_xml_find_down(pPr, "pStyle");
	if (node)
	{
		val = docx_att(node, "w:val", "val");
		return docx_style_heading_level(info, val);
	}

	return 0;
}

/* Emit a style= attribute for a 'p' node, based on the paragraph
 * properties of either a DOCX w:p or a PPTX a:p. */
static void
emit_paragraph_style(fz_context *ctx, fz_xml *p, doc_info *info)
{
	fz_xml *pPr = fz_xml_find_down(p, "pPr");
	fz_xml *jc;
	fz_xml *ind;
	const char *val;
	const char *css;
	float left = 0;
	float first = 0;

	if (pPr == NULL)
		return;

	jc = fz_xml_find_down(pPr, "jc");
	if (jc)
		val = fz_xml_att(jc, "w:val");
	else
		val = NULL;
	if (val == NULL)
		val = fz_xml_att(pPr, "algn");
	css = paragraph_align_css(val);

	ind = fz_xml_find_down(pPr, "ind");
	if (ind)
	{
		if ((val = fz_xml_att(ind, "w:left")) != NULL ||
			(val = fz_xml_att(ind, "w:start")) != NULL)
			left = fz_atoi(val) / 20.0f; /* twips to points */
		if ((val = fz_xml_att(ind, "w:firstLine")) != NULL)
			first = fz_atoi(val) / 20.0f;
		else if ((val = fz_xml_att(ind, "w:hanging")) != NULL)
			first = -fz_atoi(val) / 20.0f;
	}

	/* PowerPoint keeps indentation in EMU (1pt = 12700 EMU) and uses
	 * a level number when an explicit left margin is not present. */
	if ((val = fz_xml_att(pPr, "marL")) != NULL)
		left = fz_atoi(val) / 12700.0f;
	else if ((val = fz_xml_att(pPr, "lvl")) != NULL)
		left = fz_atoi(val) * 18.0f;
	if ((val = fz_xml_att(pPr, "indent")) != NULL)
		first = fz_atoi(val) / 12700.0f;

	if (left < 0)
		left = 0;
	if (left > 400)
		left = 400;
	if (first > 200)
		first = 200;
	if (first < -200)
		first = -200;

	if (css == NULL && left <= 0 && first == 0)
		return;

	fz_write_string(ctx, info->out, " style=\"");
	if (css)
		fz_write_string(ctx, info->out, css);
	if (left > 0)
		fz_write_printf(ctx, info->out, "margin-left:%.1fpt;", left);
	if (first != 0)
		fz_write_printf(ctx, info->out, "text-indent:%.1fpt;", first);
	fz_write_string(ctx, info->out, "\"");
}

/* A DOCX toggle (w:b, w:i) is on when present without a w:val, or with a
 * truthy w:val. PowerPoint stores the same information as a b="1"/i="1"
 * attribute on a:rPr. */
static int
run_toggle_on(fz_xml *rPr, const char *tag, const char *att)
{
	fz_xml *node;
	const char *val;

	if (rPr == NULL)
		return 0;

	val = fz_xml_att(rPr, att);
	if (val)
		return val[0] != 0 && strcmp(val, "0") && strcmp(val, "false");

	node = fz_xml_find_down(rPr, tag);
	if (node == NULL)
		return 0;

	val = fz_xml_att(node, "w:val");
	if (val == NULL)
		return 1;

	return val[0] != 0 && strcmp(val, "0") && strcmp(val, "false") && strcmp(val, "off");
}

static int
cell_grid_span(fz_xml *tc)
{
	fz_xml *tcPr = fz_xml_find_down(tc, "tcPr");
	fz_xml *gs = tcPr ? fz_xml_find_down(tcPr, "gridSpan") : NULL;
	const char *val;
	int span = 1;

	if (gs)
	{
		val = fz_xml_att(gs, "w:val");
		if (val == NULL)
			val = fz_xml_att(gs, "val");
		if (val)
			span = fz_atoi(val);
	}
	if (span < 1)
		span = 1;
	if (span > 64)
		span = 64;
	return span;
}

static void
emit_table_cell_open(fz_context *ctx, fz_xml *tc, doc_info *info)
{
	int span = cell_grid_span(tc);

	if (span > 1)
		fz_write_printf(ctx, info->out, "<td colspan=\"%d\" style=\"", span);
	else
		fz_write_string(ctx, info->out, "<td style=\"");

	fz_write_string(ctx, info->out,
		"border:1px solid #999999;padding:0.2em 0.3em;vertical-align:top;overflow-wrap:break-word;\">");
}

static void
process_doc_stream(fz_context *ctx, fz_xml *xml, fz_xml *rels, const char *file, doc_info *info, int do_pages)
{
	fz_xml *pos;
	fz_xml *next;
	const char *paragraph_style = NULL;
	const char *inline_style = NULL;
	int run_bold = 0;
	int run_italic = 0;

#ifdef DEBUG_OFFICE_TO_HTML
	fz_write_printf(ctx, fz_stddbg(ctx), "process_doc_stream:\n");
	fz_output_xml(ctx, fz_stddbg(ctx), xml, 0);
#endif

	/* First off, see if we can do page numbers. */
	if (do_pages)
	{
		pos = fz_xml_find_dfs(xml, "lastRenderedPageBreak", NULL, NULL);
		if (pos)
		{
			/* We *can* do page numbers, so start here. */
			fz_write_string(ctx, info->out, "<div id=\"page1\">\n");
			info->page = 1;
		}
	}

	/* Now walk the tree for real. */
	pos = xml;
	while (pos)
	{
		/* When we arrive on a node, check if it's a 't'. */
		if (fz_xml_is_tag(pos, "t"))
		{
			show_text(ctx, pos, info);
			/* Do NOT go down, we've already dealt with that. */
		}
		else if (fz_xml_is_tag(pos, "br"))
		{
			if (paragraph_style && strcmp(paragraph_style, "pre"))
			{
				fz_write_printf(ctx, info->out, "<br/>\n");
			}
			else
			{
				fz_write_printf(ctx, info->out, "\n");
			}
		}
		else if (fz_xml_is_tag(pos, "footnoteReference"))
		{
			show_footnote(ctx, pos, info);
			/* Do NOT go down, we've already dealt with that. */
		}
		else if (fz_xml_is_tag(pos, "tabs"))
		{
			/* Don't walk through tabs, or we will hit lots of 'tab' entries and
			 * output incorrect information. */
		}
		else if (fz_xml_is_tag(pos, "drawing"))
		{
			fz_xml *blip = fz_xml_find_dfs(pos, "blip", NULL, NULL);
			if (blip)
			{
				show_image(ctx, pos, blip, rels, file, info);
				/* Do NOT go down, the image has already been dealt with. */
			}
			else
			{
				next = fz_xml_down(pos);
				if (next)
				{
					pos = next;
					continue;
				}
			}
		}
		else if (fz_xml_is_tag(pos, "pict") || fz_xml_is_tag(pos, "object"))
		{
			fz_xml *imagedata = fz_xml_find_dfs(pos, "imagedata", NULL, NULL);
			if (imagedata)
			{
				show_image(ctx, pos, imagedata, rels, file, info);
				/* Do NOT go down, the image has already been dealt with. */
			}
			else
			{
				next = fz_xml_down(pos);
				if (next)
				{
					pos = next;
					continue;
				}
			}
		}
		else if (fz_xml_is_tag(pos, "pic"))
		{
			/* PowerPoint pictures. */
			fz_xml *blip = fz_xml_find_dfs(pos, "blip", NULL, NULL);
			if (blip)
			{
				show_image(ctx, pos, blip, rels, file, info);
				/* Do NOT go down, the image has already been dealt with. */
			}
			else
			{
				next = fz_xml_down(pos);
				if (next)
				{
					pos = next;
					continue;
				}
			}
		}
		else if (fz_xml_is_tag(pos, "blip"))
		{
			/* Image used as the fill of a PowerPoint shape. */
			fz_xml *top = NULL;
			fz_xml *up = fz_xml_up(pos);
			while (up)
			{
				if (fz_xml_is_tag(up, "buBlip"))
					break; /* Picture bullet, not slide content. */
				if (fz_xml_is_tag(up, "sp") || fz_xml_is_tag(up, "pic"))
				{
					top = up;
					break;
				}
				up = fz_xml_up(up);
			}
			if (top)
				show_image(ctx, top, pos, rels, file, info);
		}
		else if (fz_xml_is_tag(pos, "Fallback"))
		{
			/* Fallback repeats whatever the Choice branch already provided. */
		}
		else if (fz_xml_is_tag(pos, "rStyle"))
		{
			inline_style = fz_xml_att(pos, "w:val");
			if (inline_style)
			{
				if (!strcmp(inline_style, "VerbatimChar"))
					inline_style = "tt";
				else
				{
					if (0)
						fz_write_printf(ctx, info->out, "<!-- %s -->", inline_style);
					inline_style = NULL;
				}
				if (inline_style)
					fz_write_printf(ctx, info->out, "<%s>", inline_style);
			}
		}
		else
		{
			fz_xml *down;
			if (fz_xml_is_tag(pos, "lineBreak"))
			{
				fz_write_string(ctx, info->out, "\n");
			}
			else if (fz_xml_is_tag(pos, "p"))
			{
				int heading_level = get_docx_heading_level(info, pos);
				fz_xml *pPr = fz_xml_find_down(pos, "pPr");
				fz_xml *pStyle = pPr ? fz_xml_find_down(pPr, "pStyle") : NULL;
				const char *style_val = NULL;

				paragraph_style = NULL;

				if (pStyle)
				{
					style_val = fz_xml_att(pStyle, "w:val");
					if (style_val == NULL)
						style_val = fz_xml_att(pStyle, "val");
				}

				if (heading_level >= 1 && heading_level <= 6)
				{
					static const char *heading_tags[] =
					{
						"h1", "h2", "h3", "h4", "h5", "h6"
					};

					paragraph_style = heading_tags[heading_level - 1];
					fz_write_printf(ctx, info->out, "<%s", paragraph_style);
				}
				else if (style_val && !strcmp(style_val, "SourceCode"))
				{
					paragraph_style = "pre";
					fz_write_string(ctx, info->out, "<pre");
				}
				else
				{
					fz_write_string(ctx, info->out, "<p");
				}

				emit_paragraph_style(ctx, pos, info);
				fz_write_string(ctx, info->out, ">");

				/* An empty paragraph has no child to descend into, so it
				 * would otherwise never be closed by the pop-up handling
				 * below. Close it here to keep the markup balanced. */
				if (fz_xml_down(pos) == NULL)
				{
					if (paragraph_style)
					{
						fz_write_printf(ctx, info->out, "</%s>\n", paragraph_style);
						paragraph_style = NULL;
					}
					else
					{
						fz_write_string(ctx, info->out, "</p>\n");
					}
				}
			}
			else if (fz_xml_is_tag(pos, "tbl"))
			{
				fz_write_string(ctx, info->out,
					"<table style=\"width:100%;border-collapse:collapse;margin:0.5em 0;\">\n");
			}
			else if (fz_xml_is_tag(pos, "tr"))
			{
				fz_write_string(ctx, info->out, "<tr>\n");
			}
			else if (fz_xml_is_tag(pos, "tc"))
			{
				emit_table_cell_open(ctx, pos, info);
			}
			else if (fz_xml_is_tag(pos, "r"))
			{
				fz_xml *rPr = fz_xml_find_down(pos, "rPr");

				run_bold = run_toggle_on(rPr, "b", "b") || run_toggle_on(rPr, "bCs", "bCs");
				run_italic = run_toggle_on(rPr, "i", "i") || run_toggle_on(rPr, "iCs", "iCs");

				if (run_bold)
					fz_write_string(ctx, info->out, "<b>");
				if (run_italic)
					fz_write_string(ctx, info->out, "<i>");
			}
			else if (fz_xml_is_tag(pos, "tab"))
			{
				fz_write_string(ctx, info->out, "\t");
			}
			else if (do_pages && fz_xml_is_tag(pos, "lastRenderedPageBreak"))
			{
				if (info->page)
					fz_write_string(ctx, info->out, "\n</div>\n");
				info->page++;
				fz_write_printf(ctx, info->out, "<div id=\"page%d\">\n", info->page);
			}
			/* Try to move down. */
			down = fz_xml_down(pos);
			if (down)
			{
				/* We can move down, easy! */
				pos = down;
				continue;
			}
		}
		/* Try moving to next. */
		next = fz_xml_next(pos);
		if (next)
		{
			/* We can move to next, easy! */
			pos = next;
			continue;
		}

		/* If we can't go down, or next, pop up until we
		 * find somewhere we can go next from. */
		while (1)
		{
			/* OK. So move up. */
			pos = fz_xml_up(pos);
			/* Check for hitting the top. */
			if (pos == NULL)
				break;
			/* We've returned to a node. See if it's a 'p'. */
			if (fz_xml_is_tag(pos, "p"))
			{
				if (paragraph_style)
				{
					fz_write_printf(ctx, info->out, "</%s>\n", paragraph_style);
					paragraph_style = NULL;
				}
				else
				{
					fz_write_string(ctx, info->out, "</p>\n");
				}
			}
			else if (fz_xml_is_tag(pos, "r"))
			{
				/* Close any inline formatting opened for this run. */
				if (inline_style)
				{
					fz_write_printf(ctx, info->out, "</%s>", inline_style);
					inline_style = NULL;
				}
				if (run_italic)
				{
					fz_write_string(ctx, info->out, "</i>");
					run_italic = 0;
				}
				if (run_bold)
				{
					fz_write_string(ctx, info->out, "</b>");
					run_bold = 0;
				}
			}
			else if (fz_xml_is_tag(pos, "tc"))
			{
				fz_write_string(ctx, info->out, "</td>\n");
			}
			else if (fz_xml_is_tag(pos, "tr"))
			{
				fz_write_string(ctx, info->out, "</tr>\n");
			}
			else if (fz_xml_is_tag(pos, "tbl"))
			{
				fz_write_string(ctx, info->out, "</table>\n");
			}
			next = fz_xml_next(pos);
			if (next)
			{
				pos = next;
				break;
			}
		}
	}

	if (do_pages && info->page)
		fz_write_string(ctx, info->out, "\n</div>\n");
}

static char *make_rel_name(fz_context *ctx, const char *file);
static fz_xml *try_parse_xml_archive_entry(fz_context *ctx, fz_archive *arch, const char *filename, int preserve_white);

static void
process_item(fz_context *ctx, fz_archive *arch, const char *file, doc_info *info, int do_pages)
{
	fz_xml *xml = fz_parse_xml_archive_entry(ctx, arch, file, 1);
	fz_xml *rels = NULL;
	char *file_rels = NULL;

	fz_var(rels);
	fz_var(file_rels);

	fz_try(ctx)
	{
		file_rels = make_rel_name(ctx, file);
		rels = try_parse_xml_archive_entry(ctx, arch, file_rels, 0);
		process_doc_stream(ctx, xml, rels, file, info, do_pages);
	}
	fz_always(ctx)
	{
		fz_drop_xml(ctx, rels);
		fz_free(ctx, file_rels);
		fz_drop_xml(ctx, xml);
	}
	fz_catch(ctx)
		fz_rethrow(ctx);
}

static void
process_rootfile(fz_context *ctx, fz_archive *arch, const char *file, doc_info *info)
{
	fz_xml *xml = fz_parse_xml_archive_entry(ctx, arch, file, 0);

	fz_try(ctx)
	{
		/* FIXME: Should really search for these just inside 'spine'. */
		fz_xml *pos = fz_xml_find_dfs(xml, "itemref", NULL, NULL);
		while (pos)
		{
			char *idref = fz_xml_att(pos, "idref");
			fz_xml *item = fz_xml_find_dfs(xml, "item", "id", idref);
			while (item)
			{
				char *type = fz_xml_att(item, "media-type");
				char *href = fz_xml_att(item, "href");
				if (type && href && !strcmp(type, "application/xml"))
				{
					process_item(ctx, arch, href, info, 1);
				}
				item = fz_xml_find_next_dfs(pos, "item", "id", idref);
			}
			pos = fz_xml_find_next_dfs(pos, "itemref", NULL, NULL);
		}
	}
	fz_always(ctx)
		fz_drop_xml(ctx, xml);
	fz_catch(ctx)
		fz_rethrow(ctx);
}

/* XLSX support */
static char *
make_rel_name(fz_context *ctx, const char *file)
{
	size_t z = strlen(file);
	char *s = fz_malloc(ctx, z + 12);
	char *t;
	const char *p;
	const char *slash = file;

	for (p = file; *p != 0; p++)
		if (*p == '/')
			slash = p+1;

	t = s;
	if (slash != file)
	{
		memcpy(t, file, slash - file);
		t += slash - file;
	}
	memcpy(t, "_rels/", 6);
	t += 6;
	memcpy(t, file + (slash - file), z - (slash - file));
	t += z - (slash - file);
	memcpy(t, ".rels", 6);

	return s;
}

static char *lookup_rel(fz_context *ctx, fz_xml *rels, const char *id)
{
	fz_xml *pos;

	if (id == NULL)
		return NULL;

	pos = fz_xml_find_dfs(rels, "Relationship", NULL, NULL);
	while (pos)
	{
		char *id2 = fz_xml_att(pos, "Id");

		if (id2 && !strcmp(id, id2))
			return fz_xml_att(pos, "Target");

		pos = fz_xml_find_next_dfs(pos, "Relationship", NULL, NULL);
	}

	return NULL;
}

static void
send_cell_formatting(fz_context *ctx, doc_info *info)
{
	if (info->col_signalled == 0)
	{
		fz_write_string(ctx, info->out, "<tr>\n");
		info->col_signalled = 1;
		if (info->col_at > 1)
			fz_write_string(ctx, info->out, "<td>");
	}

	/* Send the label */
	while (info->col_signalled < info->col_at)
	{
		fz_write_string(ctx, info->out, "</td>");
		info->col_signalled++;
		if (info->col_signalled < info->col_at)
			fz_write_string(ctx, info->out, "<td>");
	}
	if (info->sheet_name && info->sheet_name[0])
		fz_write_printf(ctx, info->out, "<td id=\"%s!%s\">", info->sheet_name, info->label);
	else
		fz_write_printf(ctx, info->out, "<td id=\"%s\">", info->label);
}

static void
show_shared_string(fz_context *ctx, fz_xml *v, doc_info *info)
{
	const char *t = fz_xml_text(fz_xml_down(v));
	int n = fz_atoi(t);

	if (n < 0 || n >= info->shared_strings_len)
		return;

	if (info->shared_strings[n] == NULL ||
		info->shared_strings[n][0] == 0)
		return;

	send_cell_formatting(ctx, info);
	/* Then send the strings. */
	doc_escape(ctx, info->out, info->shared_strings[n]);
}

/* Google docs maxes columns out at ZZZ = 18278.
 * Excel (and similar) max out at XFD = 16384.
 */
#define MAX_GOOGLE_DOC_COLUMN 18278

static int
col_from_label(const char *label)
{
	int col = 0;
	int len = 26;
	int base = 0;

	/* If we can't read the column, return 0. */
	if (label == NULL || *label < 'A' || *label > 'Z')
		return 0;

	/*	Each section (A-Z, AA-ZZ, AAA-ZZZ etc) is of len 'len', and starts
	 *	at base index 'base'. Each section is 26 times as long, and starts
	 *	at base + len from the previous section.
	 *
	 *	A:	col = 26 * 0 + 0 + 0
	 *	AA:	col = (26 * 0 + 0 + 0) * 26 + 0 + 26 = 26
	 *	AAA:	col = (((26 * 0 + 0 + 0) * 26 + 0 + 26)*26 + 0 + 26*26 = 26 + 26 * 26
	 */
	do
	{
		col = 26 * col + (*label++) - 'A' + base;
		if (col > MAX_GOOGLE_DOC_COLUMN)
			return 0;
		base += len;
		len *= 26;
	}
	while (*label >= 'A' && *label <= 'Z');

	return col+1;
}

static void
show_cell_text(fz_context *ctx, fz_xml *top, doc_info *info)
{
	fz_xml *pos = top;
	fz_xml *next;

	while (pos)
	{
		char *text = fz_xml_text(pos);

		if (text)
		{
			send_cell_formatting(ctx, info);
			doc_escape(ctx, info->out, text);
		}

		/* Always try to move down. */
		next = fz_xml_down(pos);
		if (next)
		{
			/* We can move down, easy! */
			pos = next;
			continue;
		}

		if (pos == top)
			break;

		/* We can't move down, try moving to next. */
		next = fz_xml_next(pos);
		if (next)
		{
			/* We can move to next, easy! */
			pos = next;
			continue;
		}

		/* If we can't go down, or next, pop up until we
		 * find somewhere we can go next from. */
		while (1)
		{
			/* OK. So move up. */
			pos = fz_xml_up(pos);
			/* Check for hitting the top. */
			if (pos == top)
				pos = NULL;
			if (pos == NULL)
				break;
			next = fz_xml_next(pos);
			if (next)
			{
				pos = next;
				break;
			}
		}
	}
}

static void
arrived_at_cell(fz_context *ctx, doc_info *info, const char *label)
{
	int col;

	/* If we have a label queued, and no label is given here, then we're
	 * processing a 'cell' callback after having had a 'cellname'
	 * callback. So don't signal it twice! */
	if (label == NULL && info->label)
		return;

	col = label ? col_from_label(label) : 0;

	fz_free(ctx, info->label);
	info->label = NULL;
	info->label = label ? fz_strdup(ctx, label) : NULL;
	info->col_at = col;
}

static void
show_cell(fz_context *ctx, fz_xml *cell, doc_info *info)
{
	char *t = fz_xml_att(cell, "t");
	fz_xml *v = fz_xml_find_down(cell, "v");
	const char *r = fz_xml_att(cell, "r");

	arrived_at_cell(ctx, info, r);
	if (t && t[0] == 's' && t[1] == 0)
		show_shared_string(ctx, v, info);
	else
		show_cell_text(ctx, v, info);
}

static void
new_row(fz_context *ctx, doc_info *info)
{
	if (info->col_signalled)
	{
		/* We've sent at least one cell. So need to close the
		 * td and tr */
		fz_write_string(ctx, info->out, "</td>\n</tr>\n");
	}
	else
	{
		/* We've not sent anything for this row. Keep the counts
		 * correct. */
		fz_write_string(ctx, info->out, "<tr></tr>\n");
	}
	info->col_at = 1;
	info->col_signalled = 0;
	fz_free(ctx, info->label);
	info->label = NULL;
}

static void
process_sheet(fz_context *ctx, fz_archive *arch, const char *name, const char *file, doc_info *info)
{
	fz_xml *xml = fz_parse_xml_archive_entry(ctx, arch, file, 1);

#ifdef DEBUG_OFFICE_TO_HTML
	fz_write_printf(ctx, fz_stddbg(ctx), "process_sheet:\n");
	fz_output_xml(ctx, fz_stddbg(ctx), xml, 0);
#endif

	fz_write_printf(ctx, info->out, "<table id=\"%s\">\n", name);

	info->sheet_name = name;
	info->col_at = 0;
	info->col_signalled = 0;

	fz_try(ctx)
	{
		fz_xml *pos = xml;
		fz_xml *next;

		while (pos)
		{
			/* When we arrive on a node, check if it's a cell. */
			if (fz_xml_is_tag(pos, "c"))
			{
				show_cell(ctx, pos, info);
				/* Do NOT go down, we've already dealt with that. */
			}
			else
			{
				/* Try to move down. */
				next = fz_xml_down(pos);
				if (next)
				{
					/* We can move down, easy! */
					pos = next;
					continue;
				}
			}
			/* Try moving to next. */
			next = fz_xml_next(pos);
			if (next)
			{
				/* We can move to next, easy! */
				pos = next;
				continue;
			}

			/* If we can't go down, or next, pop up until we
			 * find somewhere we can go next from. */
			while (1)
			{
				/* OK. So move up. */
				pos = fz_xml_up(pos);
				/* Check for hitting the top. */
				if (pos == NULL)
					break;

				/* We've returned to a node. See if it's a 'row'. */
				if (fz_xml_is_tag(pos, "row"))
					new_row(ctx, info);

				next = fz_xml_next(pos);
				if (next)
				{
					pos = next;
					break;
				}
			}
		}
		if (info->col_signalled)
			fz_write_printf(ctx, info->out, "</td>\n</tr>\n");
		fz_write_printf(ctx, info->out, "</table>\n");
	}
	fz_always(ctx)
		fz_drop_xml(ctx, xml);
	fz_catch(ctx)
		fz_rethrow(ctx);
}

static void
process_slide(fz_context *ctx, fz_archive *arch, const char *file, doc_info *info)
{
	/* Keep the slides visually apart when several are laid out in one
	 * continuous flow. */
	if (info->page > 0)
		fz_write_string(ctx, info->out, "<hr style=\"margin:1em 0;border:0;border-top:1px solid #cccccc;\"/>\n");
	fz_write_printf(ctx, info->out, "<div id=\"slide%d\" style=\"margin:0.5em 0;\">\n", info->page++);
	process_item(ctx, arch, file, info, 0);
	fz_write_printf(ctx, info->out, "</div>\n");
}

static char *
make_absolute_path(fz_context *ctx, const char *abs, const char *rel)
{
	const char *a = abs;
	const char *aslash = a;
	int up = 0;
	size_t z1, z2;
	char *s;

	if (rel == NULL)
		return NULL;
	if (abs == NULL || *rel == '/')
		return fz_strdup(ctx, rel);

	for (a = abs; *a != 0; a++)
		if (*a == '/')
			aslash = a+1;

	while (rel[0] == '.')
	{
		if (rel[1] == '/')
			rel += 2;
		else if (rel[1] == '.' && rel[2] == '/')
			rel += 3, up++;
		else
			fz_throw(ctx, FZ_ERROR_FORMAT, "Unresolvable path");
	}
	if (rel[0] == 0)
		fz_throw(ctx, FZ_ERROR_FORMAT, "Unresolvable path");

	while (up)
	{
		/* Drop the basename first, then walk back over one directory. */
		if (aslash != abs)
			aslash--;
		while (aslash != abs && aslash[-1] != '/')
			aslash--;

		up--;
	}

	z1 = aslash - abs;
	z2 = strlen(rel);
	s = fz_malloc(ctx, z1 + z2 + 1);
	if (z1)
		memcpy(s, abs, z1);
	memcpy(s+z1, rel, z2+1);

	return s;
}

static float
vml_style_length(const char *style, const char *name)
{
	size_t n = strlen(name);
	const char *p = style;

	while (p && *p)
	{
		char *end;
		float v;

		while (*p == ' ' || *p == '\t' || *p == ';')
			++p;

		if (fz_strncasecmp(p, name, n) == 0 && p[n] == ':')
		{
			p += n + 1;
			while (*p == ' ' || *p == '\t')
				++p;
			v = strtof(p, &end);
			p = end;

			if (p[0] == 'i' && p[1] == 'n')
				v *= 72;
			else if (p[0] == 'c' && p[1] == 'm')
				v *= 72.0f / 2.54f;
			else if (p[0] == 'm' && p[1] == 'm')
				v *= 72.0f / 25.4f;
			else if (p[0] == 'p' && p[1] == 'x')
				v *= 0.75f;
			else if (p[0] == 'e' && p[1] == 'm')
				v *= 12;

			return v;
		}

		p = strchr(p, ';');
		if (p)
			++p;
	}

	return 0;
}

static float
group_width_scale(fz_xml *node)
{
	float scale = 1;
	fz_xml *up = fz_xml_up(node);

	while (up)
	{
		if (fz_xml_is_tag(up, "grpSp"))
		{
			fz_xml *pr = fz_xml_find_down(up, "grpSpPr");
			fz_xml *xfrm = pr ? fz_xml_find_down(pr, "xfrm") : NULL;
			fz_xml *ext = xfrm ? fz_xml_find_down(xfrm, "ext") : NULL;
			fz_xml *chext = xfrm ? fz_xml_find_down(xfrm, "chExt") : NULL;
			const char *es = ext ? fz_xml_att(ext, "cx") : NULL;
			const char *cs = chext ? fz_xml_att(chext, "cx") : NULL;
			int e = es ? fz_atoi(es) : 0;
			int c = cs ? fz_atoi(cs) : 0;

			if (e > 0 && c > 0)
				scale *= (float)e / c;
		}
		up = fz_xml_up(up);
	}

	return scale;
}

/* Return the horizontal offset of a floating (wp:anchor) image in points,
 * relative to the left edge of the text area. Inline images return 0. */
static float
docx_anchor_x(fz_xml *drawing, float content_left)
{
	fz_xml *anchor;
	fz_xml *posH;
	fz_xml *posOffset;
	const char *rel;
	const char *val;
	float x;

	if (drawing == NULL)
		return 0;

	anchor = fz_xml_find_dfs(drawing, "anchor", NULL, NULL);
	if (anchor == NULL)
		return 0;

	posH = fz_xml_find_down(anchor, "positionH");
	if (posH == NULL)
		return 0;

	posOffset = fz_xml_find_down(posH, "posOffset");
	if (posOffset == NULL)
		return 0;

	val = fz_xml_text(fz_xml_down(posOffset));
	if (val == NULL)
		return 0;

	x = fz_atoi(val) / 12700.0f;
	rel = fz_xml_att(posH, "relativeFrom");
	if (rel == NULL)
		rel = fz_xml_att(posH, "wp:relativeFrom");
	if (rel && !strcmp(rel, "page"))
		x -= content_left;
	if (x < 0)
		x = 0;

	return x;
}

static void
show_image(fz_context *ctx, fz_xml *drawing, fz_xml *image, fz_xml *rels, const char *file, doc_info *info)
{
	const char *id = NULL;
	const char *target;
	char *path = NULL;
	float w = 0;
	int block = 1;
	int anchor = 0;
	int img_pct = 0;
	float x_pct = 0;
	const char *div_align = NULL;

	if (image == NULL || rels == NULL || file == NULL)
		return;

	if (fz_xml_is_tag(image, "blip"))
	{
		/* Prefer the vector version when a document carries both. */
		fz_xml *svg = fz_xml_find_dfs(drawing, "svgBlip", NULL, NULL);
		if (svg)
			id = fz_xml_att(svg, "r:embed");
		if (id == NULL)
			id = fz_xml_att(image, "r:embed");
		if (id == NULL)
			id = fz_xml_att(image, "r:link");
	}
	else
	{
		id = fz_xml_att(image, "r:id");
		if (id == NULL)
			id = fz_xml_att(image, "r:href");
	}

	if (id == NULL)
		return;

	target = lookup_rel(ctx, rels, id);
	if (target == NULL || target[0] == 0)
		return;
	if (strstr(target, "://"))
		return; /* External image, not part of the package. */

	fz_try(ctx)
	{
		char *p;
		fz_xml *extent;
		const char *cxs;

		path = make_absolute_path(ctx, file, target);

		/* Some producers use backslashes in relationship targets. */
		for (p = path; *p; ++p)
			if (*p == '\\')
				*p = '/';

		extent = fz_xml_find_dfs(drawing, "extent", NULL, NULL);
		if (extent == NULL)
		{
			fz_xml *xfrm = fz_xml_find_dfs(drawing, "xfrm", NULL, NULL);
			if (xfrm)
				extent = fz_xml_find_dfs(xfrm, "ext", NULL, NULL);
		}
		if (extent)
		{
			cxs = fz_xml_att(extent, "cx");
			if (cxs)
				w = fz_atoi(cxs) / 12700.0f;
		}
		else
		{
			/* Legacy VML picture, where the size lives in the style. */
			fz_xml *shape = fz_xml_find_dfs(drawing, "shape", NULL, NULL);
			const char *style = shape ? fz_xml_att(shape, "style") : NULL;
			if (style)
				w = vml_style_length(style, "width");
		}

		/* Map a shape inside a PowerPoint group into slide coordinates. */
		if (w > 0)
			w *= group_width_scale(drawing);

		/* A PowerPoint picture placeholder may inherit its size from the
		 * slide layout; fall back to the full slide width. */
		if (w <= 0 && info->content_width > 0 && fz_xml_is_tag(drawing, "pic"))
			w = info->content_width;

		/* Size relative to the text area so the picture keeps its
		 * proportions whatever width the reader lays out at. */
		if (w > 0 && info->content_width > 0)
		{
			img_pct = (int)(w * 100.0f / info->content_width + 0.5f);
			if (img_pct < 1)
				img_pct = 1;
			if (img_pct > 100)
				img_pct = 100;
		}

		/* A wp:anchor is a floating image. Word records its horizontal
		 * position, so carry that over as a percentage of the text width
		 * and keep the image in the normal flow (no absolute placement,
		 * which would drift as the text reflows). A wp:inline image stays
		 * inline so small icons keep flowing with text. Other producers
		 * (VML, PowerPoint) are still treated as centred blocks. */
		anchor = fz_xml_find_dfs(drawing, "anchor", NULL, NULL) != NULL;
		block = fz_xml_find_dfs(drawing, "inline", NULL, NULL) == NULL;

		if (anchor)
		{
			fz_xml *anchor_node = fz_xml_find_dfs(drawing, "anchor", NULL, NULL);
			fz_xml *posH = anchor_node ? fz_xml_find_down(anchor_node, "positionH") : NULL;
			fz_xml *align = posH ? fz_xml_find_down(posH, "align") : NULL;
			const char *align_val = align ? fz_xml_text(fz_xml_down(align)) : NULL;
			float x = docx_anchor_x(drawing, info->content_left);

			if (align_val && (!strcmp(align_val, "center") || !strcmp(align_val, "centre")))
				div_align = "text-align:center;";
			else if (align_val && (!strcmp(align_val, "right") || !strcmp(align_val, "end")))
				div_align = "text-align:right;";

			if (info->content_width > 0 && div_align == NULL && x > 0)
			{
				x_pct = x * 100.0f / info->content_width;
				if (img_pct > 0 && x_pct > 100 - img_pct)
					x_pct = 100 - img_pct;
				if (img_pct == 0 && x_pct > 90)
					x_pct = 90;
				if (x_pct < 0)
					x_pct = 0;
			}

			if (x_pct > 0)
			{
				/* Size the container to the picture and push it right;
				 * the picture itself then fills that container. This keeps
				 * both the offset and the width relative to the text area. */
				float div_w = img_pct > 0 ? (float)img_pct : 100.0f - x_pct;

				fz_write_printf(ctx, info->out,
					"<div style=\"margin-top:0.4em;margin-bottom:0.4em;"
					"margin-left:%.1f%%;width:%.1f%%;\">",
					x_pct, div_w);
			}
			else
			{
				fz_write_string(ctx, info->out,
					"<div style=\"margin-top:0.4em;margin-bottom:0.4em;");
				if (div_align)
					fz_write_string(ctx, info->out, div_align);
				fz_write_string(ctx, info->out, "\">");
			}
		}
		else if (block)
		{
			fz_write_string(ctx, info->out,
				"<div style=\"text-align:center;margin:0.4em 0;\">");
		}

		fz_write_string(ctx, info->out, "<img src=\"");
		doc_escape(ctx, info->out, path);
		fz_write_string(ctx, info->out, "\"");
		if (w > 0)
		{
			if (anchor && x_pct > 0)
				fz_write_string(ctx, info->out, " width=\"100%\"");
			else if (img_pct > 0)
				fz_write_printf(ctx, info->out, " width=\"%d%%\"", img_pct);
			else
				fz_write_printf(ctx, info->out, " width=\"%d\"", (int)(w + 0.5f));
		}
		fz_write_string(ctx, info->out, "/>");

		if (anchor || block)
			fz_write_string(ctx, info->out, "</div>\n");
	}
	fz_always(ctx)
	{
		fz_free(ctx, path);
	}
	fz_catch(ctx)
	{
		fz_ignore_error(ctx);
	}
}

static char *
collate_t_content(fz_context *ctx, fz_xml *top)
{
	char *val = NULL;
	fz_xml *next;
	fz_xml *pos = fz_xml_down(top);

	while (pos != top)
	{
		/* Capture all the 't' content. */
		if (fz_xml_is_tag(pos, "t"))
		{
			/* Remember the content. */
			char *s = fz_xml_text(fz_xml_down(pos));

			if (s == NULL)
			{
				/* Do nothing */
			}
			else if (val == NULL)
				val = fz_strdup(ctx, s);
			else
			{
				char *val2;
				size_t z1 = strlen(val);
				size_t z2 = strlen(s) + 1;
				fz_try(ctx)
				{
					val2 = fz_malloc(ctx, z1 + z2);
				}
				fz_catch(ctx)
				{
					fz_free(ctx, val);
					fz_rethrow(ctx);
				}
				memcpy(val2, val, z1);
				memcpy(val2 + z1, s, z2);
				fz_free(ctx, val);
				val = val2;
			}
			/* Do NOT go down, we've already dealt with that. */
		}
		else if (fz_xml_is_tag(pos, "rPr") || fz_xml_is_tag(pos, "rPh"))
		{
			/* We do not want the 't' content from within these. */
		}
		else
		{
			/* Try to move down. */
			next = fz_xml_down(pos);
			if (next)
			{
				/* We can move down, easy! */
				pos = next;
				continue;
			}
		}
		/* Try moving to next. */
		next = fz_xml_next(pos);
		if (next)
		{
			/* We can move to next, easy! */
			pos = next;
			continue;
		}

		/* If we can't go down, or next, pop up until we
		 * find somewhere we can go next from. */
		while (1)
		{
			/* OK. So move up. */
			pos = fz_xml_up(pos);
			/* Check for hitting the top. */
			if (pos == top)
				break;
			next = fz_xml_next(pos);
			if (next)
			{
				pos = next;
				break;
			}
		}
	}

	return val;
}

static fz_xml *
try_parse_xml_archive_entry(fz_context *ctx, fz_archive *arch, const char *filename, int preserve_white)
{
	if (!fz_has_archive_entry(ctx, arch, filename))
		return NULL;

	return fz_parse_xml_archive_entry(ctx, arch, filename, preserve_white);
}

static void
load_shared_strings(fz_context *ctx, fz_archive *arch, fz_xml *rels, doc_info *info, const char *file)
{
	fz_xml *pos = fz_xml_find_dfs(rels, "Relationship", "Type", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings");
	const char *ss_file = fz_xml_att(pos, "Target");
	char *resolved = NULL;
	fz_xml *xml = NULL;

	if (ss_file == NULL)
		return;

	fz_var(xml);
	fz_var(resolved);

	fz_try(ctx)
	{
		resolved = make_absolute_path(ctx, file, ss_file);
		xml = fz_parse_xml_archive_entry(ctx, arch, resolved, 1);

		pos = fz_xml_find_dfs(xml, "si", NULL, NULL);
		while (pos)
		{
			char **ss = fz_push_list(ctx, info->shared_strings);

			*ss = collate_t_content(ctx, pos);

			pos = fz_xml_find_next_dfs(pos, "si", NULL, NULL);
		}
	}
	fz_always(ctx)
	{
		fz_drop_xml(ctx, xml);
		fz_free(ctx, resolved);
	}
	fz_catch(ctx)
		fz_rethrow(ctx);
}

static void
load_footnotes(fz_context *ctx, fz_archive *arch, fz_xml *rels, doc_info *info, const char *file)
{
	char *resolved = NULL;
	fz_xml *xml = NULL;
	char *str = NULL;

	fz_var(xml);
	fz_var(str);
	fz_var(resolved);

	fz_try(ctx)
	{
		fz_xml *pos;

		resolved = make_absolute_path(ctx, file, "footnotes.xml");
		xml = try_parse_xml_archive_entry(ctx, arch, resolved, 1);
		if (xml == NULL)
			break;

		pos = fz_xml_find_dfs(xml, "footnote", NULL, NULL);
		while (pos)
		{
			int n = fz_atoi(fz_xml_att(pos, "w:id"));

			if (n < 0 || n >= INT_MAX)
			{
				fz_warn(ctx, "Footnote %d out of range", n);
			}
			else
			{
				str = collate_t_content(ctx, pos);
				if (str)
				{
					if (n >= info->footnotes_len)
						fz_extend_list(ctx, info->footnotes, n+1 - info->footnotes_len);

					info->footnotes[n] = str;
					str = NULL;
				}
			}
			pos = fz_xml_find_next_dfs(pos, "footnote", NULL, NULL);
		}
	}
	fz_always(ctx)
	{
		fz_drop_xml(ctx, xml);
		fz_free(ctx, resolved);
		fz_free(ctx, str);
	}
	fz_catch(ctx)
		fz_rethrow(ctx);
}

static void
compute_doc_content_width(fz_context *ctx, fz_xml *xml, doc_info *info)
{
	fz_xml *body = fz_xml_find_dfs(xml, "body", NULL, NULL);
	fz_xml *sect = body ? fz_xml_find_down(body, "sectPr") : NULL;
	fz_xml *pgsz = NULL;
	fz_xml *pgmar = NULL;
	const char *s;
	int w = 11906; /* A4 width in twips */
	int l = 1440;
	int r = 1440;

	/* Prefer the final, body level section properties. Documents with more
	 * than one section carry per-paragraph sectPr entries; the body level
	 * one (the last section) governs the page size used for layout. */
	if (sect == NULL)
	{
		fz_xml *pos = fz_xml_find_dfs(xml, "sectPr", NULL, NULL);
		while (pos)
		{
			sect = pos;
			pos = fz_xml_find_next_dfs(pos, "sectPr", NULL, NULL);
		}
	}

	if (sect)
	{
		pgsz = fz_xml_find_down(sect, "pgSz");
		pgmar = fz_xml_find_down(sect, "pgMar");
	}

	if (pgsz && (s = fz_xml_att(pgsz, "w:w")) != NULL)
		w = fz_atoi(s);
	if (pgmar)
	{
		if ((s = fz_xml_att(pgmar, "w:left")) != NULL)
			l = fz_atoi(s);
		if ((s = fz_xml_att(pgmar, "w:right")) != NULL)
			r = fz_atoi(s);
	}

	if (w - l - r > 0)
	{
		info->content_width = (w - l - r) / 20.0f; /* twips to points */
		info->content_left = l / 20.0f;
	}
}

static void
compute_presentation_width(fz_context *ctx, fz_xml *xml, doc_info *info)
{
	fz_xml *sldsz = fz_xml_find_dfs(xml, "sldSz", NULL, NULL);
	const char *s;

	if (sldsz && (s = fz_xml_att(sldsz, "cx")) != NULL)
	{
		float w = fz_atoi(s) / 12700.0f;
		if (w > 0)
			info->content_width = w;
	}
}

static void
process_office_document(fz_context *ctx, fz_archive *arch, const char *file, doc_info *info)
{
	char *file_rels;
	fz_xml *xml = NULL;
	fz_xml *rels = NULL;
	char *resolved_rel = NULL;

	if (file == NULL)
		return;

	file_rels = make_rel_name(ctx, file);

	fz_var(resolved_rel);

	fz_var(rels);
	fz_var(xml);

	fz_try(ctx)
	{
		fz_xml *pos;

		rels = fz_parse_xml_archive_entry(ctx, arch, file_rels, 0);
		xml = fz_parse_xml_archive_entry(ctx, arch, file, 1);

		/* XLSX */
		pos = fz_xml_find_dfs(xml, "sheet", NULL, NULL);
		if (pos)
		{
			load_shared_strings(ctx, arch, rels, info, file);
			while (pos)
			{
				char *name = fz_xml_att(pos, "name");
				char *id = fz_xml_att(pos, "r:id");
				char *sheet = lookup_rel(ctx, rels, id);

				if (sheet)
				{
					resolved_rel = make_absolute_path(ctx, file, sheet);
					process_sheet(ctx, arch, name, resolved_rel, info);
					fz_free(ctx, resolved_rel);
					resolved_rel = NULL;
				}
				pos = fz_xml_find_next_dfs(pos, "sheet", NULL, NULL);
			}
			break;
		}

		/* Let's try it as a powerpoint */
		pos = fz_xml_find_dfs(xml, "sldId", NULL, NULL);
		if (pos)
		{
			compute_presentation_width(ctx, xml, info);
			while (pos)
			{
				char *id = fz_xml_att(pos, "r:id");
				char *sheet = lookup_rel(ctx, rels, id);

				if (sheet)
				{
					resolved_rel = make_absolute_path(ctx, file, sheet);
					process_slide(ctx, arch, resolved_rel, info);
					fz_free(ctx, resolved_rel);
					resolved_rel = NULL;
				}
				pos = fz_xml_find_next_dfs(pos, "sldId", NULL, NULL);
			}
			break;
		}

		/* Let's try it as word. */
		{
			compute_doc_content_width(ctx, xml, info);
			load_docx_styles(ctx, arch, rels, file, info);
			load_footnotes(ctx, arch, rels, info, file);
			process_doc_stream(ctx, xml, rels, file, info, 1);
		}
	}
	fz_always(ctx)
	{
		fz_drop_xml(ctx, xml);
		fz_drop_xml(ctx, rels);
		fz_free(ctx, resolved_rel);
		fz_free(ctx, file_rels);
	}
	fz_catch(ctx)
		fz_rethrow(ctx);
}

static void
process_office_document_properties(fz_context *ctx, fz_archive *arch, const char *file, doc_info *info)
{
	fz_xml *xml = NULL;
	char *title;

	fz_var(xml);

	fz_try(ctx)
	{
		fz_xml *pos;

		xml = fz_parse_xml_archive_entry(ctx, arch, file, 1);

		pos = fz_xml_find_dfs(xml, "title", NULL, NULL);
		title = fz_xml_text(fz_xml_down(pos));
		if (title)
		{
			fz_write_string(ctx, info->out, "<title>");
			doc_escape(ctx, info->out, title);
			fz_write_string(ctx, info->out, "</title>");
		}
	}
	fz_always(ctx)
	{
		fz_drop_xml(ctx, xml);
	}
	fz_catch(ctx)
		fz_rethrow(ctx);
}

static const char office_css[] =
	"<style>"
	"@page{margin:1.2em 1.5em}"
	"body{margin:0.3em 0.5em;font-family:serif;overflow-wrap:break-word;}"
	"p{margin:0.4em 0;line-height:1.35;overflow-wrap:break-word;}"
	"table{width:100%;border-collapse:collapse;margin:0.5em 0;}"
	"td,th{border:1px solid #999999;padding:0.2em 0.3em;vertical-align:top;overflow-wrap:break-word;}"
	"td p,th p{margin:0;}"
	"img{max-width:100%;height:auto;}"
	"h1{display:block;font-weight:bold;font-size:1.6em;margin:0.8em 0 0.4em;}"
	"h2{display:block;font-weight:bold;font-size:1.4em;margin:0.7em 0 0.3em;}"
	"h3{display:block;font-weight:bold;font-size:1.2em;margin:0.6em 0 0.3em;}"
	"h4,h5,h6{display:block;font-weight:bold;font-size:1.05em;margin:0.5em 0 0.2em;}"
	"</style>\n";

static fz_buffer *
fz_office_to_html(fz_context *ctx, fz_html_font_set *set, fz_buffer *buffer_in, fz_archive *dir, fz_office_to_html_opts *opts)
{
	fz_stream *stream = NULL;
	fz_archive *archive = NULL;
	fz_buffer *buffer_out = NULL;
	fz_xml *xml = NULL;
	fz_xml *pos = NULL;
	fz_xml *rels = NULL;
	const char *schema = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument";
	const char *schema_props = "http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties";
	doc_info info = { 0 };
	int i;

	fz_var(archive);
	fz_var(stream);
	fz_var(buffer_out);
	fz_var(xml);
	fz_var(rels);

	if (opts)
		info.opts = *opts;

	fz_try(ctx)
	{
		if (dir)
			archive = fz_keep_archive(ctx, dir);
		else if (buffer_in)
		{
			stream = fz_open_buffer(ctx, buffer_in);
			archive = fz_open_archive_with_stream(ctx, stream);
		}
		buffer_out = fz_new_buffer(ctx, 1024);
		info.out = fz_new_output_with_buffer(ctx, buffer_out);

		/* Is it an HWPX ?*/
		xml = try_parse_xml_archive_entry(ctx, archive, "META-INF/container.xml", 0);
		if (xml)
		{
			pos = fz_xml_find_dfs(xml, "rootfile", "media-type", "application/hwpml-package+xml");
			if (!pos)
				fz_throw(ctx, FZ_ERROR_FORMAT, "Archive not hwpx.");

			while (pos)
			{
				const char *file = fz_xml_att(pos, "full-path");
				process_rootfile(ctx, archive, file, &info);
				pos = fz_xml_find_next_dfs(pos, "rootfile", "media-type", "application/hwpml-package+xml");
			}
			fz_close_output(ctx, info.out);
			break;
		}

		/* Try other types */
		{
			xml = try_parse_xml_archive_entry(ctx, archive, "_rels/.rels", 0);

			fz_write_string(ctx, info.out, "<html>\n<head>\n");

			fz_write_string(ctx, info.out, office_css);

			pos = fz_xml_find_dfs(xml, "Relationship", "Type", schema_props);
			if (pos)
			{
				const char *file = fz_xml_att(pos, "Target");
				process_office_document_properties(ctx, archive, file, &info);
			}

			fz_write_string(ctx, info.out, "</head>\n<body>\n");
			pos = fz_xml_find_dfs(xml, "Relationship", "Type", schema);
			if (!pos)
				fz_throw(ctx, FZ_ERROR_FORMAT, "Archive not docx.");

			while (pos)
			{
				const char *file = fz_xml_att(pos, "Target");
				if (file)
					process_office_document(ctx, archive, file, &info);
				pos = fz_xml_find_next_dfs(pos, "Relationship", "Type", schema);
			}
		}

		fz_close_output(ctx, info.out);
	}
	fz_always(ctx)
	{
		fz_drop_xml(ctx, rels);
		fz_drop_xml(ctx, xml);
		for (i = 0; i < info.shared_strings_len; ++i)
			fz_free(ctx, info.shared_strings[i]);
		fz_free(ctx, info.shared_strings);
		for (i = 0; i < info.footnotes_len; ++i)
			fz_free(ctx, info.footnotes[i]);
		fz_free(ctx, info.footnotes);
		docx_free_styles(ctx, &info);
		fz_drop_output(ctx, info.out);
		fz_free(ctx, info.label);
		fz_drop_archive(ctx, archive);
		fz_drop_stream(ctx, stream);
	}
	fz_catch(ctx)
	{
		fz_drop_buffer(ctx, buffer_out);
		fz_rethrow(ctx);
	}

#ifdef DEBUG_OFFICE_TO_HTML
	{
		unsigned char *storage;
		size_t len = fz_buffer_storage(ctx, buffer_out, &storage);
		fz_write_printf(ctx, fz_stddbg(ctx), "fz_office_to_html: Output buffer, len=%zd:\n", len);
		fz_write_buffer(ctx, fz_stddbg(ctx), buffer_out);
	}
#endif

	return buffer_out;
}

/* Office document handler */

static fz_buffer *
office_to_html(fz_context *ctx, fz_html_font_set *set, fz_buffer *buf, fz_archive *zip)
{
	fz_office_to_html_opts opts = { 0 };

	return fz_office_to_html(ctx, set, buf, zip, &opts);
}

static const fz_htdoc_format fz_htdoc_office =
{
	"Office document",
	office_to_html,
	0, 1,
	FZ_HTML_FLAVOR_DEFAULT
};

static fz_document *
office_open_document(fz_context *ctx, const fz_document_handler *handler, fz_stream *file, fz_stream *accel, fz_archive *zip, void *state)
{
	fz_buffer *buf = NULL;
	fz_buffer *convert = NULL;
	fz_stream *stm = NULL;
	fz_archive *arch = NULL;
	fz_document *doc = NULL;
	unsigned char *bufdata = NULL;
	size_t buflen = 0;
	int is_zip = 0;

	fz_var(buf);
	fz_var(stm);
	fz_var(arch);
	fz_var(doc);

	fz_try(ctx)
	{
		/* Keep the package archive alive so the HTML renderer can load
		 * images from it, just like the EPUB document handler does. */
		if (zip && (fz_has_archive_entry(ctx, zip, "_rels/.rels") ||
			fz_has_archive_entry(ctx, zip, "META-INF/container.xml")))
		{
			arch = fz_keep_archive(ctx, zip);
		}
		else
		{
			if (file == NULL)
				fz_throw(ctx, FZ_ERROR_ARGUMENT, "No document data to open");

			buf = fz_read_all(ctx, file, 0);
			buflen = fz_buffer_storage(ctx, buf, &bufdata);
			is_zip = buflen >= 2 && bufdata[0] == 'P' && bufdata[1] == 'K';

			if (!is_zip)
			{
				/* Binary Word (.doc) is an OLE2 compound document, and
				 * older Word files are not archives either. antiword
				 * parses both, so route them directly without involving
				 * MuPDF's CFB reader (which can reject valid .doc files
				 * with "Invalid tree"). */
				doc = fz_open_doc_document_with_buffer(ctx, buf);
			}
			else
			{
				stm = fz_open_buffer(ctx, buf);
				arch = fz_try_open_archive_with_stream(ctx, stm);
			}
		}

		if (doc == NULL)
		{
			if (arch && fz_has_archive_entry(ctx, arch, "WordDocument"))
			{
				if (buf == NULL)
					fz_throw(ctx, FZ_ERROR_ARGUMENT, "No document data to open");
				doc = fz_open_doc_document_with_buffer(ctx, buf);
			}
			else
			{
				if (arch == NULL)
					fz_throw(ctx, FZ_ERROR_FORMAT, "Failed to open office document");
				/* fz_htdoc_open_document_with_buffer takes ownership of buf. */
				convert = buf;
				buf = NULL;
				doc = fz_htdoc_open_document_with_buffer(ctx, arch, convert, &fz_htdoc_office);
			}
		}
	}
	fz_always(ctx)
	{
		fz_drop_buffer(ctx, buf);
		fz_drop_stream(ctx, stm);
		fz_drop_archive(ctx, arch);
	}
	fz_catch(ctx)
		fz_rethrow(ctx);

	return doc;
}

static const char *office_extensions[] =
{
	"docx",
	"xlsx",
	"pptx",
	"hwpx",
	"doc",
	"dot",
	NULL
};

static const char *office_mimetypes[] =
{
	// DOC (binary Word)
	"application/msword",
	// DOCX
	"application/vnd.openxmlformats-officedocument.wordprocessingml.document",
	// XLSX
	"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
	// PPTX
	"application/vnd.openxmlformats-officedocument.presentationml.presentation",
	// HWPX
	"application/haansofthwpx",
	"application/vnd.hancom.hwpx",
	NULL
};

/* We are only ever 75% sure here, to allow a 'better' handler, such as sodochandler
 * to override us by returning 100. */
static int
office_recognize_doc_content(fz_context *ctx, const fz_document_handler *handler, fz_stream *stream, fz_archive *zip, void **state, fz_document_recognize_state_free_fn **free_state)
{
	fz_archive *arch = NULL;
	int ret = 0;
	fz_xml *xml = NULL;

	if (state)
		*state = NULL;
	if (free_state)
		*free_state = NULL;

	fz_var(arch);
	fz_var(ret);
	fz_var(xml);

	fz_try(ctx)
	{
		if (stream)
		{
			unsigned char hdr[8];
			size_t n;

			/* Peek at the header first. Binary Word (.doc) is an OLE2
			 * compound document; route it by magic because MuPDF's CFB
			 * reader can reject otherwise-valid Word files ("Invalid
			 * tree"), while antiword parses them fine. */
			fz_seek(ctx, stream, 0, SEEK_SET);
			n = fz_read(ctx, stream, hdr, sizeof hdr);
			if (n == sizeof hdr &&
				hdr[0] == 0xd0 && hdr[1] == 0xcf && hdr[2] == 0x11 && hdr[3] == 0xe0 &&
				hdr[4] == 0xa1 && hdr[5] == 0xb1 && hdr[6] == 0x1a && hdr[7] == 0xe1)
			{
				ret = 75;
				break;
			}
			fz_seek(ctx, stream, 0, SEEK_SET);

			arch = fz_try_open_archive_with_stream(ctx, stream);
			if (arch == NULL)
				break;
		}
		else
			arch = fz_keep_archive(ctx, zip);

		/* Binary MS Word documents are CFB containers with a WordDocument
		 * stream; those are handled by source/html/doc.c using antiword. */
		if (arch && fz_has_archive_entry(ctx, arch, "WordDocument"))
		{
			ret = 75;
			break;
		}

		xml = fz_try_parse_xml_archive_entry(ctx, arch, "META-INF/container.xml", 0);
		if (xml)
		{
			if (fz_xml_find_dfs(xml, "rootfile", "media-type", "application/hwpml-package+xml"))
				ret = 75; /* HWPX */
			break;
		}
		xml = fz_try_parse_xml_archive_entry(ctx, arch, "_rels/.rels", 0);
		if (xml)
		{
			if (fz_xml_find_dfs(xml, "Relationship", "Type", "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"))
			{
				ret = 75; /* DOCX | PPTX | XLSX */
			}
			break;
		}
	}
	fz_always(ctx)
	{
		fz_drop_xml(ctx, xml);
		fz_drop_archive(ctx, arch);
	}
	fz_catch(ctx)
		fz_rethrow(ctx);

	return ret;
}

fz_document_handler office_document_handler =
{
	NULL,
	office_open_document,
	office_extensions,
	office_mimetypes,
	office_recognize_doc_content
};

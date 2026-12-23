package io.freemytv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;

/** Cinema uses the same resident images as the poster layout. Text and shaders are prepared between frames. */
final class Cinema {
    static final float CY = 80;
    private static final float COLUMN = Gallery.COLUMN;
    private LauncherPalette colors = LauncherPalette.LIGHT;
    private final float k;
    private final Context context;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint detailTitle, title, copy, detailCopy, meta, category, label, key, clock, status, badge;
    private final RectF box = new RectF();
    final Mono mono;
    private final List<String> heading = new ArrayList<>(), body = new ArrayList<>();
    private final String[] names = new String[Recs.MAX_SHOWN];
    private final String[] sourceNames = new String[Recs.MAX_SHOWN];
    private final float[] captionSize = new float[Recs.MAX_SHOWN];
    private final boolean[] marks = new boolean[Recs.MAX_SHOWN];
    private final boolean pt = "pt".equals(Ui.language);
    private final String listName = Ui.tr("My List");
    private String above = "", facts = "", score = "", action = "", holdAction = "", weather = "", symbol;
    private float firstY, actionY, actionWidth, scoreLeft, scoreWidth;
    private boolean empty;
    private HomeData.Weather lastWeather;
    private int weatherPrefs = -1;

    Cinema(Context context, float k) {
        this.context = context;
        this.k = k;
        detailTitle = face(Ui.displayMedium, 61, colors.ink);
        detailTitle.setLetterSpacing(-.032f);
        title = face(Ui.displayMedium, 69, colors.ink);
        title.setLetterSpacing(-.034f);
        category = face(Ui.semibold, 21, colors.muted);
        category.setLetterSpacing(.14f);
        copy = face(Ui.regular, 27, colors.text);
        detailCopy = face(Ui.regular, 26, colors.text);
        meta = face(Ui.medium, 24, colors.text);
        pageFacts = face(Ui.medium, 24, colors.text);
        label = face(Ui.medium, 23, colors.ink);
        key = face(Ui.semibold, 23, colors.onSelected);
        badge = face(Ui.semibold, 20, colors.ink);
        clock = face(Ui.light, 42, colors.ink);
        status = face(Ui.medium, 22, colors.muted);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(1.5f * k);
        mono = new Mono(context, k);
    }

    void setPalette(LauncherPalette next) {
        colors = next;
        mono.setPalette(next);
        for (Paint p : new Paint[]{detailTitle,title,label,badge,clock}) p.setColor(next.ink);
        for (Paint p : new Paint[]{copy,detailCopy,meta,pageFacts}) p.setColor(next.text);
        category.setColor(next.muted);
        status.setColor(next.muted);
        key.setColor(next.onSelected);
    }

    private TextPaint face(android.graphics.Typeface font, float size, int color) {
        return new TextPaint(Ui.text(font, size * k, color));
    }

    void outline(Canvas c, RectF r, float radius, float focus) {
        if (focus < .01f) return;
        box.set(r);
        box.inset(-5 * k, -5 * k);
        edge.setStrokeWidth(4 * k);
        edge.setColor(Ui.alpha(colors.ink, focus));
        c.drawRoundRect(box, radius + 5 * k, radius + 5 * k, edge);
    }

    private static String clean(String s) { return s == null ? "" : s.trim(); }

    private static String fit(String s, TextPaint font, float width) {
        return TextUtils.ellipsize(s, font, width, TextUtils.TruncateAt.END).toString();
    }

    /** Uses Android's line breaking for titles without spaces too. */
    private static void lines(String s, TextPaint font, float width, int max, List<String> out) {
        out.clear();
        s = s.replace('\n', ' ').replace('\r', ' ').trim();
        if (s.isEmpty()) return;
        if (font.measureText(s) <= width) { out.add(s); return; }
        android.text.StaticLayout layout = android.text.StaticLayout.Builder.obtain(s, 0, s.length(), font, (int) width)
                .setIncludePad(false).setMaxLines(max).setEllipsize(TextUtils.TruncateAt.END).build();
        for (int i = 0; i < layout.getLineCount(); i++) {
            int start = layout.getLineStart(i);
            String line = fit(s.substring(start, i + 1 == max ? s.length() : layout.getLineEnd(i)).trim(), font, width);
            if (line.endsWith("…")) {
                int sentence = Math.max(line.lastIndexOf('.'), Math.max(line.lastIndexOf('!'), line.lastIndexOf('?')));
                int word = line.lastIndexOf(' ');
                if (sentence > line.length() / 2) line = line.substring(0, sentence + 1);
                else if (word > line.length() / 2) line = line.substring(0, word).trim() + "…";
            }
            out.add(line);
        }
    }

    private Recs.Pick bound;
    private String lastTitle, lastOverview, lastMeta, lastRating, lastYear, lastApp, lastTab, lastWhen;
    private boolean lastSaved;
    private int lastPosition = -1, lastSize = -1, lastExtra = -1;
    private String positionText;
    private float positionWidth;
    void bind(Recs recs, List<Recs.Pick> cards, int position, String tab, boolean library, int extra) {
        if (position != lastPosition || cards.size() != lastSize || extra != lastExtra) {
            lastPosition = position;
            lastSize = cards.size();
            lastExtra = extra;
            positionText = (position + 1) + " / " + lastSize + (extra > 0 && position + 1 == lastSize ? "    →  +" + extra : "");
            positionWidth = badge.measureText(positionText);
        }
        for (int i = 0; i < cards.size(); i++) {
            Recs.Pick item = cards.get(i);
            if (sourceNames[i] != item.title || names[i] == null) {
                String caption = clean(item.title);
                label.setTextSize(23*k);
                float width = label.measureText(caption);
                if (width > Gallery.WIDTH*k && width < Gallery.WIDTH*k*1.16f)
                    label.setTextSize(23*k*(Gallery.WIDTH-1)*k/width);
                captionSize[i] = label.getTextSize();
                names[i] = fit(caption, label, Gallery.WIDTH * k);
                sourceNames[i] = item.title;
            }
            marks[i] = recs.saved(item);
        }
        Recs.Pick p = position < cards.size() ? cards.get(position) : null;
        boolean saved = p != null && marks[position];
        if (p == bound && lastTab == tab && (p == null || (lastTitle == p.title && lastOverview == p.overview
                && lastMeta == p.meta && lastRating == p.rating && lastYear == p.year && lastApp == p.app && lastWhen == p.when && lastSaved == saved))) return;
        bound = p;
        lastTab = tab;
        lastSaved = saved;
        empty = p == null;
        if (empty) {
            title.setTextSize(69 * k);
            above = "";
            facts = score = action = holdAction = "";
            lines(library ? listName : tab, title, 1500 * k, 2, heading);
            String hint = library ? (pt ? "Segure OK em um filme ou série para guardar aqui. Também é possível adicionar títulos pela busca."
                    : "Hold OK on a movie or show to save it here. You can also add titles from search.")
                    : (pt ? "Ainda não há destaques nesta aba." : "No picks in this tab yet.");
            lines(hint, copy, 950 * k, 3, body);
            return;
        }
        lastTitle = p.title;
        lastOverview = p.overview;
        lastMeta = p.meta;
        lastRating = p.rating;
        lastYear = p.year;
        lastApp = p.app;
        lastWhen = p.when;
        String service = clean(Recs.serviceName(p));
        String kind = "tv".equals(p.kind) ? Ui.tr("Shows") : Ui.tr("Movies");
        above = (p.sport ? Ui.tr("Sports") : p.rental ? Ui.tr("Rentals") : service.isEmpty() ? kind : service).toUpperCase(Ui.locale());
        String detail = clean(p.sport ? p.when : p.meta);
        String synopsis = clean(p.sport ? p.meta : p.overview);
        if (p.sport) {
            int split = detail.indexOf(" · ");
            if (split > 0) {
                String league = detail.substring(0, split);
                above = league.toUpperCase(Ui.locale());
                detail = detail.substring(split + 3);
                if (synopsis.startsWith(league + " · ")) synopsis = synopsis.substring(split + 3);
            }
            if (detail.equals(lastRating)) detail = "";
        }
        if (!service.isEmpty() && detail.endsWith(service)) detail = detail.substring(0, detail.length() - service.length()).trim();
        if (detail.endsWith("·")) detail = detail.substring(0, detail.length() - 1).trim();
        if (lastYear != null && !lastYear.isEmpty()) detail = lastYear + (detail.isEmpty() ? "" : "  ·  " + detail);
        above = fit(above, category, COLUMN * k);
        score = fit(clean(lastRating), badge, 385 * k);
        scoreWidth = badge.measureText(score) + 22 * k;
        facts = fit(detail, meta, COLUMN * k - (score.isEmpty() ? 0 : scoreWidth + 21 * k));
        scoreLeft = 80 * k + (facts.isEmpty() ? 0 : meta.measureText(facts) + 21 * k);
        formatTitle(clean(lastTitle), title, heading);
        lines(synopsis, copy, COLUMN * k, 3, body);
        // Centre the block, including the action. A two-line title never pushes the
        // action below the photo. Missing copy leaves no reserved blank paragraphs.
        float span = Gallery.actionOffset(heading.size(), body.size());
        firstY = (Gallery.CENTER - (span + 15) / 2) * k;
        actionY = firstY + span * k;
        action = p.sport ? (pt ? "Transmissões" : "Where to watch")
                : p.id < 0 ? (pt ? "Abrir no Plex" : "Open in Plex")
                : (pt ? "Ver detalhes" : "View details");
        actionWidth = key.measureText(action);
        holdAction = p.sport ? (!p.live && p.startMs > System.currentTimeMillis()
                ? (pt ? "Segure OK para ver o lembrete" : "Hold OK for reminder options") : "")
                : (pt ? "Segure OK para " : "Hold OK to ") + (saved
                ? (pt ? "remover da lista" : "remove from list") : (pt ? "salvar na lista" : "save to list"));
    }

    /** Keep film and subtitle together where possible, in both views. */
    private void formatTitle(String name, TextPaint font, List<String> out) {
        float space = COLUMN * k;
        font.setTextSize((font == title ? 69 : 61) * k);
        float width = font.measureText(name);
        if (width > 1.85f * space) font.setTextSize(53 * k);
        int colon = name.indexOf(": ");
        if (colon > 0 && font.measureText(name) > space && font.measureText(name, 0, colon + 1) <= space
                && font.measureText(name, colon + 2, name.length()) <= space) {
            out.clear();
            out.add(name.substring(0, colon + 1));
            out.add(name.substring(colon + 2));
        } else {
            lines(name, font, space, 2, out);
        }
    }

    void details(Canvas c, boolean focus, boolean trailerFocus, boolean loading, boolean rowHint) {
        if (heading.isEmpty()) return;
        if (empty) {
            float y = 460*k;
            for (String line : heading) {
                c.drawText(line,(1920*k-title.measureText(line))/2,y,title);
                y += 74*k;
            }
            for (String line : body) {
                c.drawText(line,(1920*k-copy.measureText(line))/2,y,copy);
                y += 38*k;
            }
            return;
        }
        float x = 80*k, y = firstY;
        c.drawText(above,x,y,category);
        for (int i=0; i<heading.size(); i++) {
            y += (i == 0 ? 80 : 71)*k;
            c.drawText(heading.get(i),x-2*k,y,title);
        }
        y += 49*k;
        if (!facts.isEmpty()) c.drawText(facts, x, y, meta);
        if (!score.isEmpty()) {
            box.set(scoreLeft, y - 24 * k, scoreLeft + scoreWidth, y + 8 * k);
            if (bound.sport && bound.live) {
                paint.setColor(0xFFC92636);
                c.drawRoundRect(box, 7 * k, 7 * k, paint);
                badge.setColor(0xFFFFFFFF);
            } else {
                edge.setStrokeWidth(1.5f * k);
                edge.setColor(colors.edge);
                c.drawRoundRect(box, 7 * k, 7 * k, edge);
            }
            c.drawText(score, scoreLeft + 11 * k, y - k, badge);
            badge.setColor(colors.ink);
        }
        for (int i = 0; i < body.size(); i++) c.drawText(body.get(i), x, y + (53 + i * 37) * k, copy);
        if (lastSize > 1) {
            float end = 1840*k - positionWidth, cy = 1020*k;
            badge.setColor(colors.muted);
            c.drawText(positionText, end, cy + Ui.halfCap(badge), badge);
            badge.setColor(colors.ink);
            float left = end - 164*k;
            paint.setColor(colors.surface);
            c.drawRoundRect(left,cy-2*k,left+140*k,cy+2*k,2*k,2*k,paint);
            paint.setColor(colors.ink);
            c.drawRoundRect(left,cy-2*k,left+140*k*(lastPosition+1)/lastSize,cy+2*k,2*k,2*k,paint);
        }
        if (!focus) return;
        float cy = actionY;
        boolean trailer = hasTrailerAction(bound);
        int inactive = colors.surface;
        boolean neutral = trailerFocus || rowHint;
        paint.setColor(neutral ? inactive : colors.ink);
        c.drawRoundRect(x,cy-31*k,x+actionWidth+111*k,cy+31*k,31*k,31*k,paint);
        badge.setColor(neutral ? colors.ink : colors.onSelected);
        c.drawText("OK",x+24*k,cy+7*k,badge);
        paint.setColor(Ui.alpha(neutral ? colors.ink : colors.onSelected,.35f));
        c.drawRect(x+68*k,cy-12*k,x+70*k,cy+12*k,paint);
        key.setColor(neutral ? colors.ink : colors.onSelected);
        c.drawText(action,x+87*k,cy+8*k,key);
        if (trailer) {
            float left = x+actionWidth+129*k;
            String text = loading ? (pt ? "Carregando…" : "Loading…") : (pt ? "Ver trailer" : "Watch trailer");
            int fg = trailerFocus ? colors.onSelected : colors.ink;
            paint.setColor(trailerFocus ? colors.ink : inactive);
            c.drawRoundRect(left,cy-31*k,left+key.measureText(text)+111*k,cy+31*k,31*k,31*k,paint);
            badge.setColor(fg);
            key.setColor(fg);
            c.drawText(trailerFocus ? "OK" : "↑",left+(trailerFocus ? 20 : 27)*k,cy+7*k,badge);
            Symbols.draw(context,c,"play",left+66*k,cy,22*k,fg);
            c.drawText(text,left+87*k,cy+8*k,key);
        }
        key.setColor(colors.onSelected);
        badge.setColor(colors.ink);
        if (rowHint && trailer) {
            c.drawText(pt ? "←  →   Navegar pelos títulos" : "←  →   Browse titles",x,cy+68*k,meta);
        } else if (!holdAction.isEmpty()) c.drawText(holdAction,trailer ? x : x+actionWidth+144*k,
                cy+(trailer ? 68 : 8)*k,status);
    }

    static boolean hasTrailerAction(Recs.Pick p) {
        return p != null && p.id > 0 && !p.sport;
    }

    // Full synopsis uses the same photo as the catalogue. Keep its measurements
    // separate so a catalogue refresh cannot change the open film's menu.
    private final List<String> pageTitle = new ArrayList<>(), pageText = new ArrayList<>();
    private String pageMeta;
    private final TextPaint pageFacts;
    private float pageTop;
    private boolean pageSaved;
    private int pageSize, pageIndex, pageCount;
    private String pageHint, pageDescription;

    float preparePage(Recs.Pick item, boolean saved, String fallback) {
        pageSaved = saved;
        formatTitle(clean(item.title),detailTitle,pageTitle);
        String year = clean(item.year), description = clean(item.metaWithRating());
        String line = year + (year.isEmpty() || description.isEmpty() ? "" : "  ·  ") + description;
        float measured = meta.measureText(line);
        pageFacts.setTextSize(measured > COLUMN*k ? Math.max(20*k,24*k*COLUMN*k/measured) : 24*k);
        pageMeta = fit(line,pageFacts,COLUMN*k);
        String summary = clean(item.overview);
        if (summary.isEmpty()) summary = fallback;
        // No ellipsizing in the reader. Android provides the exact breaks for the
        // chosen font, so paging never consumes the start of the following line.
        android.text.StaticLayout layout = android.text.StaticLayout.Builder
                .obtain(summary,0,summary.length(),detailCopy,(int)(COLUMN*k)).setIncludePad(false).build();
        pageText.clear();
        for (int i=0; i<layout.getLineCount(); i++)
            pageText.add(summary.substring(layout.getLineStart(i),layout.getLineEnd(i)).trim());
        pageSize = Gallery.linesPerPage(pageTitle.size(), pageText.size());
        pageCount = (pageText.size() + pageSize - 1) / pageSize;
        setPage(0);
        int height = Gallery.bodyHeight(pageTitle.size(), Math.min(pageSize,pageText.size()));
        pageTop = (1080 - height - Gallery.MENU)*.5f*k;
        return pageTop+height*k;
    }

    private void setPage(int index) {
        pageIndex = index;
        String info = (pt ? "Sinopse  " : "Synopsis  ") + (index+1) + " / " + pageCount;
        pageHint = (index > 0 ? "‹    " : "") + info + (index+1 < pageCount ? "    ›" : "");
        StringBuilder spoken = new StringBuilder(info).append(". ");
        for (int i=index*pageSize; i<Math.min(pageText.size(),(index+1)*pageSize); i++)
            spoken.append(pageText.get(i)).append(' ');
        pageDescription = spoken.toString();
    }

    String pageDescription() { return pageDescription; }

    boolean changePage(int direction) {
        int next = pageIndex + direction;
        if (next < 0 || next >= pageCount) return false;
        setPage(next);
        return true;
    }

    void page(Canvas c, float a) {
        float x = 80*k, y = pageTop;
        detailTitle.setColor(Ui.alpha(colors.ink,a));
        for (int i=0; i<pageTitle.size(); i++) {
            y += 74*k;
            c.drawText(pageTitle.get(i),x-3*k,y,detailTitle);
        }
        y += 54*k;
        pageFacts.setColor(Ui.alpha(colors.text,a));
        c.drawText(pageMeta,x,y,pageFacts);
        detailCopy.setColor(Ui.alpha(colors.text,a));
        y += 20*k;
        int end = Math.min(pageText.size(),(pageIndex+1)*pageSize);
        for (int i=pageIndex*pageSize; i<end; i++) {
            y += Gallery.LINE*k;
            c.drawText(pageText.get(i),x,y,detailCopy);
        }
        if (pageCount > 1) {
            float cx = (Gallery.ART_LEFT+Gallery.RIGHT)*.5f*k;
            status.setColor(Ui.alpha(colors.muted,a));
            c.drawText(pageHint,cx-status.measureText(pageHint)*.5f,832*k,status);
            status.setColor(colors.muted);
        }
    }

    void menuIcon(Canvas c, int i, float x, float y, int color) {
        if (i<2) {
            Symbols.draw(context,c,i==0 ? "tv" : "play",x,y,24*k,color);
            return;
        }
        edge.setColor(color);
        edge.setStrokeCap(Paint.Cap.ROUND);
        edge.setStrokeWidth(3*k);
        float d = 10*k;
        if (i==2) {
            c.drawLine(x-d,y,x+d,y,edge);
            if (!pageSaved) c.drawLine(x,y-d,x,y+d,edge);
        } else {
            c.drawLine(x-d,y-d,x+d,y+d,edge);
            c.drawLine(x-d,y+d,x+d,y-d,edge);
        }
    }

    void caption(Canvas c, RectF card, RectF enlarged, int i, float f, boolean selected) {
        if (marks[i]) {
            float x = enlarged.right - 31 * k, y = enlarged.top + 30 * k;
            paint.setColor(0xDB11131A);
            c.drawCircle(x, y, 18 * k, paint);
            edge.setStrokeCap(Paint.Cap.ROUND);
            edge.setStrokeWidth(3 * k);
            edge.setColor(0xFFFFFFFF);
            c.drawLine(x - 7 * k, y, x - 2 * k, y + 5 * k, edge);
            c.drawLine(x - 2 * k, y + 5 * k, x + 8 * k, y - 5 * k, edge);
        }
        if (names[i] != null && card.left >= 0 && card.right <= 1920 * k) {
            label.setTextSize(captionSize[i]);
            label.setColor(selected ? colors.ink : colors.muted);
            c.drawText(names[i], card.left, card.bottom + (34 + 6 * f) * k, label);
        }
    }

    void status(Canvas c, float right, String time, HomeData.Weather wx, String sleep, String tip) {
        if (tip != null) {
            c.drawText(tip, right - status.measureText(tip), CY * k + Ui.halfCap(status), status);
            return;
        }
        float cy = CY * k;
        c.drawText(time, right - clock.measureText(time), cy + Ui.halfCap(clock), clock);
        right -= clock.measureText(time) + 26 * k;
        if (wx != lastWeather || weatherPrefs != Prefs.version) {
            lastWeather = wx;
            weatherPrefs = Prefs.version;
            weather = Prefs.weather() && !Double.isNaN(wx.temp) ? HomeData.degrees(wx.temp) : "";
            symbol = Symbols.weather(wx.code, wx.isDay);
        }
        String info = sleep;
        if (!weather.isEmpty()) {
            c.drawText(weather, right - status.measureText(weather), cy + Ui.halfCap(status), status);
            right -= status.measureText(weather) + 22 * k;
            Symbols.draw(context, c, symbol, right, cy, 23 * k, status.getColor());
            right -= 30 * k;
        }
        if (!info.isEmpty() && right - status.measureText(info) > 1330 * k) {
            c.drawText(info, right - status.measureText(info), cy + Ui.halfCap(status), status);
        }
    }
}

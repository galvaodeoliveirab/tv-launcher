package io.freemytv;

import java.text.Normalizer;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Snapshot of one submission, including two independent credit roles. */
final class SearchSpec {
    static final String[] TYPES = {"Todos", "Filmes", "Séries"};
    static final String[] GENRES = {"Todos","Ação","Animação","Aventura","Comédia","Crime","Documentário","Drama",
            "Família","Fantasia","Ficção científica","Guerra","História","Mistério","Música","Romance",
            "Suspense","Terror","Faroeste","Reality","Infantil","Filme para TV","Novela","Notícias","Talk show"};
    private static final int[] MOVIE = {0,28,16,12,35,80,99,18,10751,14,878,10752,36,9648,10402,10749,53,27,37,-1,-1,10770,-1,-1,-1};
    private static final int[] TV = {0,10759,16,10759,35,80,99,18,10751,10765,10765,10768,-1,9648,-1,-1,-1,-1,37,10764,10762,-1,10766,10763,10767};
    static final String[] SORT = {"Relevância","Popularidade","Mais recentes","Mais antigos","Maior IMDb"};
    static final int[] MIN = {0,50,55,60,65,70,75,80,85,90,95};
    int type, genre, minimum, order, actor, director;
    String actorName="", directorName="", from="", until="", text="";

    SearchSpec() {}
    SearchSpec(SearchSpec f) {
        type=f.type; genre=f.genre; minimum=f.minimum; order=f.order;
        actor=f.actor; director=f.director; actorName=f.actorName; directorName=f.directorName;
        from=f.from; until=f.until; text=f.text;
    }

    boolean person() { return actor!=0 || director!=0; }
    boolean scored() { return minimum>0 || order==4; }
    // Sorting is not a filter. Unknown ratings belong at the end unless a floor was requested.
    boolean acceptsScore(int tenths) { return minimum == 0 || tenths >= minimum; }
    int genreId(boolean tv) { return (tv?TV:MOVIE)[genre]; }
    boolean acceptsType(boolean tv) { return (type==0 || type==(tv?2:1)) && genreId(tv)>=0; }
    boolean acceptsDate(String date) {
        if (from.isEmpty() && until.isEmpty()) return true;
        return date!=null && date.length()==10 && date.compareTo(from)>=0 && (until.isEmpty() || date.compareTo(until)<=0);
    }
    static String rating(int n) { return n==0 ? "Qualquer nota" : n/10+","+n%10+"+"; }
    static int tenths(String label) {
        if (label==null || !label.startsWith("IMDb ")) return 0;
        String value=CatalogPolicy.rating(label.substring(5).replace(',','.'));
        return value.isEmpty()?0:Math.round(Float.parseFloat(value)*10);
    }
    static String fold(String s) {
        return Normalizer.normalize(s.trim().toLowerCase(Locale.ROOT),Normalizer.Form.NFD)
                .replaceAll("\\p{M}+","").replaceAll("[^\\p{L}\\p{N}]+"," ").trim();
    }

    /** Each endpoint accepts YYYY, MM/YYYY, DD/MM/YYYY or ISO. Include the whole last year/month. */
    static String endpoint(String raw,boolean end) {
        String value=raw.trim();
        if (value.isEmpty()) return "";
        LocalDate d;
        if (value.matches("[0-9]{4}")) {
            int year=Integer.parseInt(value);
            d=LocalDate.of(year,end?12:1,end?31:1);
        } else if (value.matches("[0-9]{1,2}/[0-9]{4}")) {
            String[] parts=value.split("/");
            YearMonth m=YearMonth.of(Integer.parseInt(parts[1]),Integer.parseInt(parts[0]));
            d=end?m.atEndOfMonth():m.atDay(1);
        } else if (value.contains("/")) {
            d=LocalDate.parse(value,DateTimeFormatter.ofPattern("d/M/uuuu",Locale.ROOT)
                    .withResolverStyle(java.time.format.ResolverStyle.STRICT));
        } else d=LocalDate.parse(value);
        if (d.getYear()<1800 || d.getYear()>9999) throw new IllegalArgumentException();
        return d.toString();
    }
    static String display(String iso) {
        if (iso.length() != 10) return "";
        return iso.substring(8)+"/"+iso.substring(5,7)+"/"+iso.substring(0,4);
    }
    String period() {
        if (from.isEmpty() && until.isEmpty()) return "Período";
        boolean first=from.endsWith("-01-01"), last=until.endsWith("-12-31");
        String a=first?from.substring(0,4):display(from), b=last?until.substring(0,4):display(until);
        if (a.isEmpty()) return "Até "+b;
        if (b.isEmpty()) return "Desde "+a;
        if (a.equals(b)) return a;
        return a+" – "+b;
    }
    boolean weekly() {
        return text.isEmpty() && !person() && genre == 0 && from.isEmpty() && until.isEmpty() && order == 0 && !scored();
    }

    String discover(boolean tv, int page) {
        if (weekly()) return "/trending/" + (tv ? "tv" : "movie") + "/week" + (page == 1 ? "" : "?page=" + page);
        String date=tv?"first_air_date":"primary_release_date";
        String sort=order==2?date+".desc":order==3?date+".asc":"popularity.desc";
        StringBuilder q=new StringBuilder("/discover/").append(tv?"tv":"movie")
                .append("?include_adult=false&sort_by=").append(sort).append("&page=").append(page);
        if (genreId(tv)>0) q.append("&with_genres=").append(genreId(tv));
        if (!from.isEmpty()) q.append("&").append(date).append(".gte=").append(from);
        if (!until.isEmpty()) q.append("&").append(date).append(".lte=").append(until);
        return q.toString();
    }
}

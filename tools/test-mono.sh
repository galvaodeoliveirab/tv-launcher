#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [ -z "${JAVA_HOME:-}" ]; then
  for jdk in "$HOME"/Library/Java/jdk-17*/Contents/Home; do
    if [ -x "$jdk/bin/java" ]; then export JAVA_HOME="$jdk"; fi
  done
fi
src=app/src/io/freemytv
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
cat > "$classes/MonoTest.java" <<'EOF'
package io.freemytv;
class MonoTest {
    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void rect(int[] pixels,int x,int y,int width,int height,int colour) {
        for(int j=0;j<height;j++) java.util.Arrays.fill(pixels, (j+y)*120+x,(j+y)*120+x+width,colour);
    }
    static void antenna() {
        AirLineup.Channel a = new AirLineup.Channel(12,"4-1","A");
        AirLineup.Channel b = new AirLineup.Channel(25,"4.10","B");
        AirLineup.Channel c = new AirLineup.Channel(33,"4.9","C");
        AirLineup.Channel d = new AirLineup.Channel(48,"12.1","D");
        AirLineup stations = new AirLineup(java.util.Arrays.asList(d,b,a,c), new java.util.HashSet<>(), b.key());
        require(stations.selected() == b && stations.index == 2, "last channel by stable key");
        require(stations.all.equals(java.util.Arrays.asList(a,c,b,d)), "numeric order, including minor numbers");
        stations.rebuild(true, b.key());
        require(!stations.filtered && stations.selected()==b, "empty favorites preserve focus");
        stations.toggleStar();
        stations.move(1);
        stations.toggleStar();
        stations.rebuild(true,d.key());
        require(stations.filtered && stations.visible.size()==2 && stations.selected()==d, "favorites");
        stations.move(1);
        require(stations.selected()==b, "cycle forward");
        stations.move(-1);
        require(stations.selected()==d, "cycle backward");
        stations.toggleStar();
        require(stations.filtered && stations.selected()==b, "remove last row");
        stations.toggleStar();
        require(!stations.filtered && stations.selected()==b, "remove final favorite");
        stations.toggleStar();
        stations.rebuild(true, b.key());
        require(!stations.jump("29") && !stations.jump("4.7") && !stations.jump("4."), "unknown numbers");
        require(stations.jump("4") && !stations.filtered && stations.selected()==a, "jump outside favorites");
        require(stations.jump("4.10") && stations.selected()==b, "minor channel");
        AirLineup empty = new AirLineup(java.util.Collections.emptyList(),new java.util.HashSet<>(),"");
        empty.move(1);
        empty.toggleStar();
        require(empty.selected()==null && !empty.jump("1"), "empty antenna");
        AirLineup.Schedule grid = new AirLineup.Schedule();
        grid.add(new AirLineup.Show(50,100,"ended",null),100);
        grid.add(new AirLineup.Show(100,100,"empty",null),100);
        grid.add(new AirLineup.Show(100,200,"",null),100);
        require(grid.current==null && grid.next==null,"ignore missing or expired programs");
        grid.add(new AirLineup.Show(250,400,"later",null),100);
        grid.add(new AirLineup.Show(100,200,"live",null),100);
        grid.add(new AirLineup.Show(200,250,"next",null),100);
        require("live".equals(grid.current.title) && "next".equals(grid.next.title),"schedule independent of order");
        require(grid.current.progress(80)==0 && grid.current.progress(150)==0.5f
                && grid.current.progress(210)==1,"bounded progress");
        System.out.println("Antenna: subchannels, numeric entry, favorites, wrap, schedule and progress passed");
    }
    static void filters() {
        SearchSpec f = new SearchSpec();
        require(!f.scored() && !f.person() && f.acceptsType(true) && f.acceptsType(false),"empty search");
        f.from=SearchSpec.endpoint("2020",false);
        f.until=SearchSpec.endpoint("02/2024",true);
        require(f.acceptsDate("2020-01-01") && f.acceptsDate("2024-02-29") && !f.acceptsDate("2024-03-01")
                && !f.acceptsDate("2019-12-31") && !f.acceptsDate(""),"inclusive dates");
        require("2021-08-05".equals(SearchSpec.endpoint("5/8/2021",true)),"Brazilian date");
        require("2020-12-31".equals(SearchSpec.endpoint("2020",true)),"full year");
        for(String bad:new String[]{"2021-02-29","29/02/2023","13/2022","199","0034"}) {
            try { SearchSpec.endpoint(bad,true); throw new AssertionError("accepted "+bad); }
            catch (RuntimeException ok) {}
        }
        f.actor=1; f.director=2; f.minimum=75; f.genre=7;
        SearchSpec copy = new SearchSpec(f);
        f.minimum=0; f.actor=0; f.director=0;
        require(!f.scored() && !f.person() && copy.person() && copy.scored() && copy.actor==1 && copy.director==2,"snapshot");
        require(SearchSpec.tenths("IMDb 7,5")==75 && SearchSpec.tenths("IMDb 7.5")==75 &&
                SearchSpec.tenths("TMDB 9.5")==0 && SearchSpec.tenths(null)==0 && SearchSpec.tenths("IMDb N/A")==0,"true IMDb only");
        for(boolean series : new boolean[]{true,false}) {
            String path=copy.discover(series,3);
            require(path.contains("with_genres=18") && path.contains("page=3") && !path.contains("vote_average") &&
                    path.contains((series?"first_air_date":"primary_release_date")+".lte=2024-02-29"),"proper discovery");
        }
        require(SearchSpec.fold("  Ação, Época! ").equals("acao epoca"),"accent folding");
        f.order=4;
        require(f.scored() && f.acceptsScore(0) && f.acceptsScore(87),"sorting keeps unrated titles");
        f.minimum=80;
        require(!f.acceptsScore(0) && !f.acceptsScore(79) && f.acceptsScore(80)
                && f.acceptsScore(99) && !f.acceptsScore(SearchSpec.tenths("TMDB 9.9")), "strict IMDb floor");
        f.minimum=0;
        for(int i=0;i<SearchSpec.GENRES.length;i++) {
            f.genre=i;
            require(f.acceptsType(false)||f.acceptsType(true),"genre mapping "+i);
        }
        System.out.println("Search: date ranges, accents, roles, genres, source and score checks passed");
    }
    static void voiceAndPages() {
        require(VoicePolicy.earlyMiss(2381,false) && !VoicePolicy.earlyMiss(2381,true)
                && !VoicePolicy.earlyMiss(5000,false), "one early retry");
        require(VoicePolicy.confirm(new float[]{.2f}, 1, 2000)
                && VoicePolicy.confirm(new float[]{.75f,.71f}, 2, 2100)
                && VoicePolicy.confirm(null,1,720), "confirmation");
        require(!VoicePolicy.confirm(null,1,2200) && !VoicePolicy.confirm(new float[]{-1},1,3000)
                && !VoicePolicy.confirm(new float[]{.97f,.01f},2,2500),"clear results");
        require(VoicePolicy.suggestions(java.util.Arrays.asList(" ",null,"Época","epoca!","...", " Up ", "9","4"))
                .equals(java.util.Arrays.asList("Época","Up","9")), "distinct alternatives");
        ResultWindow w = new ResultWindow();
        require(w.select(0,0)==0 && w.start==0 && w.end==0, "empty window");
        for (int n : new int[]{1,12,40,41,80,120,121,159,160,201,10000,20000}) {
            for(int i=n-1;i>=0;i--) {
                int local = w.select(i,n);
                require(w.start+local==i && local>=0 && local<ResultWindow.SIZE && w.end<=n &&
                        w.start<=i && w.end>i && w.end-w.start<=40, "result window");
            }
        }
        w.select(19,20);
        require(w.atRightEdge(20,true,false,0)==ResultWindow.Right.FETCH,"one press fetches");
        require(w.atRightEdge(20,true,false,2)==ResultWindow.Right.STAY,"held key stops at network boundary");
        require(w.atRightEdge(20,true,true,0)==ResultWindow.Right.STAY,"no double request");
        require(w.atRightEdge(20,false,false,0)==ResultWindow.Right.STAY,"end of catalogue");
        require(w.select(20,37)==20,"advance within partial page");
        w.select(39,40);
        require(w.select(40,79)==8 && w.start==32, "keep neighbours when advancing");
        require(w.select(39,79)==7, "back one without changing the visible range");
        require(w.select(31,79)==31 && w.atRightEdge(79,false,false,0)==ResultWindow.Right.LOADED, "back and forward offline");
        require(w.select(130,160)+w.start==130, "past 120");
        for (int n : new int[]{41,55,79,80,81,116,20000}) {
            w.select(0,0);
            for(int i=0;i<n;i++) {
                int local=w.select(i,n);
                require(local+w.start==i && (i<8 || local>=8), "continuous right");
            }
            for(int i=n-1;i>=0;i--) {
                int local=w.select(i,n);
                require(local+w.start==i && (i>=n-8 || w.end-i>8), "continuous left");
            }
        }
        System.out.println("Voice retry and confidence, alternative transcripts and search paging to 20,000 passed");
    }
    static void marks() {
        require(MonoMask.style("com.mercadolibre.android.mplay_tv","TV")==MonoMask.MERCADO, "market package");
        require(MonoMask.style("tv.twitch.android.app","TV")==MonoMask.TWITCH, "stream package");
        require(MonoMask.style(null,"MercadoPlay")==MonoMask.MERCADO, "market label");
        require(MonoMask.style(null,null)==MonoMask.AUTO, "unknown");
        int[] p=new int[120*72];
        java.util.Arrays.fill(p,0xffffe600);
        rect(p,40,19,12,23,0xff1f2856);
        rect(p,46,51,30,6,0xff1f2856);
        require(MonoMask.separate(p,120,72,MonoMask.MERCADO) && p[23*120+42]==-1 &&
                (p[52*120+50]>>>24)==0 && (p[0]>>>24)==0,"market ink and badge");
        java.util.Arrays.fill(p,0xff9146ff);
        rect(p,28,23,65,23,0xff000000);
        rect(p,35,23,50,17,0xffffffff);
        require(MonoMask.separate(p,120,72,MonoMask.TWITCH) && p[25*120+56]==-1 &&
                (p[45*120+75]>>>24)==0 && (p[5]>>>24)==0,"twitch countershapes");
        java.util.Arrays.fill(p,0xff101010);
        rect(p,3,22,27,29,0xffff0000);
        rect(p,12,33,6,7,0xffffffff);
        rect(p,40,27,58,15,0xffffffff);
        require(MonoMask.separate(p,120,72,MonoMask.YOUTUBE) && p[28*120+8]==-1 &&
                (p[36*120+14]>>>24)==0 && p[35*120+88]==-1,"play button");
        java.util.Arrays.fill(p,0);
        rect(p,10,24,36,23,0xffff0033);
        rect(p,23,32,6,7,0xffffffff);
        rect(p,51,24,54,23,0xffffffff);
        p[32*120+9]=0x70ff0033;
        p[32*120+105]=0x80ffffff;
        require(MonoMask.separate(p,120,72,MonoMask.YOUTUBE), "transparent wordmark");
        require(p[30*120+45]==-1 && (p[35*120+24]>>>24)==0, "wide button with a transparent triangle");
        require((p[32*120+9]>>>24)==112 && (p[32*120+105]>>>24)==128, "preserve smooth edges");
        java.util.Arrays.fill(p,0xff151515);
        require(!MonoMask.lift(p,120,72),"flat fallback");
        rect(p,22,22,14,25,0xff5fff12);
        rect(p,46,22,8,25,0xff5fff12);
        require(MonoMask.lift(p,120,72) && p[24*120+28]==-1 && (p[11]>>>24)==0, "green mask");
        java.util.Arrays.fill(p,0xff222222);
        rect(p,12,12,96,48,0xfffefefe);
        require(!MonoMask.lift(p,120,72),"solid rectangle fallback");
        for(int j=0;j<p.length;j++) p[j]=(j%2==0 ? 0xff000000 : 0xffffffff);
        require(!MonoMask.lift(p,120,72),"busy edges fallback");
        System.out.println("14 monochrome mark checks passed");
    }
    static void youtubeArt() throws java.io.IOException {
        java.awt.image.BufferedImage image = javax.imageio.ImageIO.read(
                new java.io.File("app/assets/logos/mono-youtube.png"));
        int w=image.getWidth(), h=image.getHeight();
        int[] mask=image.getRGB(0,0,w,h,null,0,w);
        require(MonoMask.separate(mask,w,h,MonoMask.YOUTUBE),"YouTube asset");
        int edges=0;
        for (int i=0; i<mask.length; i++) {
            int src=image.getRGB(i%w,i/w), a=mask[i]>>>24;
            if ((src>>>24)==0) require(a==0,"no halo");
            if ((src&0xffffff)==0xff0033) require(a==(src>>>24),"red edge");
            if (i%w>w/3 && src>>>24!=0) require(a==(src>>>24),"wordmark coverage");
            if (a>0 && a<255) edges++;
        }
        require((mask[80*w+65]>>>24)==0 && (mask[80*w+127]>>>24)==255,
                "open play triangle and complete right edge");
        require(edges>400,"anti-aliased silhouette");
        System.out.println("YouTube asset: "+edges+" partial-coverage pixels");
    }
    static void titles() throws Exception {
        TitleQuery title = new TitleQuery("  OS    Vingadores  ");
        require(title.expanded() && title.matches("Vingadores: Doutor Destino")
                && title.matches("Os Vingadores") && !title.matches("Invingadores"), "article matches");
        require(title.relevance("Os Vingadores") < title.relevance("Vingadores: Doutor Destino")
                && title.relevance("Vingadores: Doutor Destino") < title.relevance("Os Novos Vingadores")
                && title.relevance("Os Novos Vingadores") < title.relevance("Tokyo Revengers"), "title order");
        require(new TitleQuery("A Origem").matches("Origem") && new TitleQuery("The Avengers").matches("Avengers: Endgame")
                && new TitleQuery("As férias").matches("Ferias") && new TitleQuery("O Rei Leão").matches("Rei Leao"),"accent handling");
        for (String s : new String[]{"Vingadores","Os","O X","A.I. Inteligência Artificial","A-ha","Oslo","Onde os Fracos Não Têm Vez","O 2"}) {
            require(!new TitleQuery(s).expanded(),"extra request for "+s);
        }
        int series = title.leadRank("os vingadores", title.relevance("Os Vingadores"));
        int film = title.leadRank("vingadores", title.relevance("Vingadores: Doutor Destino"));
        require(series < film && film < title.relevance("Os Vingadores")
                && title.leadRank("vingadores", title.relevance("Tokyo Revengers")) == 4, "best literal and franchise in front");
        java.util.List<String> calls=new java.util.ArrayList<>();
        TitleQuery.Load page=(q,n)->{
            calls.add(q+"#"+n);
            return n==(q.equals("vingadores")?1:3);
        };
        require(title.readMore(()->true,page) && title.readMore(()->true,page)
                && !title.readMore(()->true,page), "both searches finish");
        require(calls.equals(java.util.Arrays.asList("vingadores#1","os vingadores#1",
                "os vingadores#2","os vingadores#3")), "page requests");
        TitleQuery partial=new TitleQuery("Os Vingadores");
        require(partial.readMore(()->true,(q,n)->{
            if(q.startsWith("os ")) throw new java.io.IOException();
            return true;
        }),"one query survives");
        require(!partial.readMore(()->true,(q,n)->{
            require(q.equals("os vingadores") && n==1,"retry failed term only");
            return true;
        }),"retry completes");
        new TitleQuery("A Origem").readMore(()->false,(q,n)->{ throw new AssertionError("stale query"); });
        System.out.println("Title variants, ranking, cancellation and pagination passed");
    }
    private static double luminance(int rgb) {
        double total = 0;
        for (int shift=16;shift>=0;shift-=8) {
            double c = ((rgb >> shift) & 255)/255.0;
            double linear = c <= .04045 ? c/12.92 : Math.pow((c+.055)/1.055,2.4);
            total += linear * (shift==16 ? .2126 : shift==8 ? .7152 : .0722);
        }
        return total;
    }
    private static void contrast(int fg,int bg) {
        double a=luminance(fg), b=luminance(bg);
        require((Math.max(a,b)+.05)/(Math.min(a,b)+.05)>=4.5,"theme contrast");
    }
    private static void themes() {
        for (boolean dark : new boolean[]{false,true}) {
            LauncherPalette colors=LauncherPalette.of(dark);
            require(colors.background==(dark ? 0xff000000 : 0xffffffff),"solid background");
            for (int text : new int[]{colors.ink, colors.text, colors.muted})
                for (int bg : new int[]{colors.background,colors.surface,colors.tile}) contrast(text,bg);
            contrast(colors.onSelected,colors.selected);
            contrast(colors.onSelected,colors.ink);
        }
        System.out.println("Light and dark backgrounds and 22 contrast checks passed");
    }
    public static void main(String[] args) throws Exception {
        themes();
        java.util.List<String[]> offers=new java.util.ArrayList<>();
        offers.add(new String[]{"A","Comprar","store",""});
        require("".equals(BannerPolicy.match("primary","primary",null)),"primary service");
        require("Comprar".equals(BannerPolicy.match("store",null,offers)),"paid film labelled");
        require(BannerPolicy.match("other","primary",offers)==null,"no false association");
        require(BannerPolicy.match("",null,offers)==null,"no empty package match");
        offers.add(new String[]{"A","Assinatura","store",""});
        require("".equals(BannerPolicy.match("store",null,offers)),"prefer included film");
        System.out.println("5 home banner service checks passed");
        youtubeArt();
        marks();
        antenna();
        filters();
        titles();
        voiceAndPages();
        for (int count=1; count<=80; count++) {
            for (int pos=0; pos<count; pos++) {
                int firstRow=AppRows.first(pos,count,0);
                if (pos/5 < firstRow || pos/5 >= firstRow+3) throw new AssertionError("hidden focus");
                for (int dir : new int[]{-1,1}) {
                    int horizontal=AppRows.move(pos,count,dir,0), vertical=AppRows.move(pos,count,0,dir);
                    if (horizontal/5!=pos/5 || horizontal<0 || horizontal>=count || vertical<0 || vertical>=count)
                        throw new AssertionError("app bounds");
                }
            }
        }
        require(AppRows.move(4,12,1,0)==4 && AppRows.move(9,12,0,1)==11, "short row");
        require(AppRows.move(5,10,0,-1)==0 && AppRows.move(8,10,0,1)==8, "grid limits");
        require(Gallery.VIDEO_WIDTH * 9 == Gallery.VIDEO_HEIGHT * 16, "preview aspect");
        require(Gallery.VIDEO_TOP >= 120 && Gallery.VIDEO_TOP + Gallery.VIDEO_HEIGHT <= Gallery.ROW_Y - 24, "preview clearance");
        require(AppRows.WIDTH == Gallery.WIDTH && AppRows.HEIGHT == Gallery.HEIGHT
                && Gallery.STEP - AppRows.WIDTH == 30 && Gallery.ROW_LEFT == 125, "shared five-card grid");
        require(Gallery.ROW_LEFT + (Gallery.VISIBLE-1)*Gallery.STEP + Gallery.WIDTH == Gallery.ROW_RIGHT,
                "no partial cards");
        for (int titles=1; titles<=2; titles++) {
            for (int paragraphs=0; paragraphs<=3; paragraphs++) {
                float span=Gallery.actionOffset(titles, paragraphs);
                float top=Gallery.CENTER-(span+15)/2;
                require(top-16 >= Gallery.ART_TOP-2 && top+span+31 <= Gallery.ART_BOTTOM+2,
                        "no overlap in the featured area");
            }
            int pageSize=Gallery.pageSize(titles);
            require(Gallery.bodyHeight(titles,pageSize)+Gallery.MENU <= 960, "action margin");
            require(Gallery.bodyHeight(titles,pageSize+1)+Gallery.MENU > 960, "no wasted line");
        }
        System.out.println("13 gallery and synopsis checks passed");
        for (int titles=1; titles<=2; titles++) for (int lines=1; lines<=100; lines++) {
            int step = Gallery.linesPerPage(titles,lines);
            int pages = (lines+step-1)/step;
            require(step > 0 && step <= Gallery.pageSize(titles), "page fits");
            require(pages == (lines+Gallery.pageSize(titles)-1)/Gallery.pageSize(titles), "page count");
            int seen=0;
            for (int i=0; i<pages; i++) for(int j=i*step;j<Math.min(lines,(i+1)*step);j++)
                require(j == seen++, "unbroken synopsis");
            require(seen==lines, "last line visible");
        }
        System.out.println("200 synopsis lengths and title combinations passed");
        int checks=0;
        for(int n=1;n<=CatalogPolicy.MAX;n++)for(int i=0;i<n;i++){
            int first=CardRail.firstVisible(i,n,Gallery.VISIBLE);
            if(first<0 || i<first || i>=first+Gallery.VISIBLE || first+Math.min(n,Gallery.VISIBLE)>n) throw new AssertionError();
            checks++;
        }
        for(int fps : new int[]{15,24,30,60}){
            Spring b=new Spring(.43f,.93f,0);
            b.target=1;
            for(int i=0;i<fps;i++) b.step(1f/fps);
            if(!b.settled()||b.value!=1)throw new AssertionError();
            b.target=0;
            b.step(.1f);
            b.target=1;
            b.step(.06f);
            b.target=0;
            for(int i=0;i<fps;i++) b.step(1f/fps);
            if(!b.settled()||b.value!=0)throw new AssertionError();
        }
        System.out.println("Mono: "+checks+" positions + transitions passed");
    }
}
EOF
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 8 -encoding UTF-8 -d "$classes" "$src"/{BannerPolicy,LauncherPalette,AppRows,AirLineup,TitleLinks,TitleQuery,VoicePolicy,ResultWindow,SearchSpec,MonoMask,Spring,Gallery,CardRail,CatalogPolicy,CatalogCache,ImdbIndex,ServicePolicy,ImageTransfers,ICloudCalendar}.java tests/LauncherTest.java "$classes/MonoTest.java"
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$classes" io.freemytv.LauncherTest
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$classes" io.freemytv.MonoTest


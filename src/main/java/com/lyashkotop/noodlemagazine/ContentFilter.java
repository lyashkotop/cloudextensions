package com.lyashkotop.noodlemagazine;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class ContentFilter {
    private static final Pattern ALLOWED = whole("lesbians?|girls|лесби|лесбиян(?:ка|ки|ок|ке|ку|кой|кам|ками|ках|ский|ская|ское|ские)?|девуш(?:ки|ек|кам|ками|ках)|дівчат(?:а|ам|ами|ах)?");
    private static final Pattern BLOCKED = whole(Stream.of(
            "cuckolding", "куколдство", "куколдинг", "куколдский",
            "транс", "трансы", "cuckold", "cuckolds",
            "куколд", "куколды", "куколда", "куколдом",
            "trans", "пеггинг", "пегинг", "gay",
            "gays", "gaysex", "gay sex", "homosexual",
            "homosexuals", "homosexuality", "male on male", "man on man",
            "male male", "m/m", "transgender", "transgenders",
            "transsexual", "transsexuals", "shemale", "shemales",
            "ladyboy", "ladyboys", "lady boy", "futanari",
            "anime", "animation", "hebntai", "hentai",
            "ai generated", "ai", "asmr", "асмр",
            "3d", "3dporn", "3d animated", "3danimated",
            "black man", "bbc", "pregnant", "granny",
            "grandmother", "grandmothers", "grand mother", "grand mothers",
            "scat", "furry", "femboy", "femboys",
            "sissy", "sissies", "female domination", "dominatrix",
            "pegging", "ballbasting", "ball basting", "ballbusting",
            "ball busting", "ballbuster", "ballbusters", "ball buster",
            "ball busters", "гей", "геи", "геев",
            "геями", "гейский", "гейское", "гейские",
            "гомосексуал", "гомосексуалы", "гомосексуальный", "гомосексуальное",
            "гомосексуальность", "трансгендер", "трансгендеры", "трансгендерный",
            "транссексуал", "транссексуалы", "транссексуальный", "шимейл",
            "шимейлы", "ледибой", "ледибои", "футанари",
            "фембой", "фембои", "сисси", "фем дом",
            "женское доминирование", "домина", "доминатрикс"
    ).map(word -> Stream.of(word.split(" ")).map(Pattern::quote).collect(Collectors.joining("[\\s_-]+")))
            .collect(Collectors.joining("|")));
    private static final Pattern BLOCKED_TAG = whole("pee|drain|farting|толстушки|urethra|eat[\\s_-]+poop|high[\\s_-]+heels");
    private static final Pattern PIERCED_COCK = whole("pierced[\\s_-]+cock");
    private static final Pattern DESCRIPTION = whole("hentai");

    private ContentFilter() { }

    static boolean accepts(final String title, final List<String> tags, final String description) {
        if (tags.stream().anyMatch(PIERCED_COCK.asPredicate())) return false;
        return Stream.concat(Stream.of(title), tags.stream()).anyMatch(ALLOWED.asPredicate())
                || (Stream.concat(Stream.of(title), tags.stream()).noneMatch(BLOCKED.asPredicate())
                    && tags.stream().noneMatch(BLOCKED_TAG.asPredicate())
                    && !DESCRIPTION.matcher(description).find());
    }

    private static Pattern whole(final String words) {
        return Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(?:" + words + ")(?![\\p{L}\\p{N}])");
    }

}

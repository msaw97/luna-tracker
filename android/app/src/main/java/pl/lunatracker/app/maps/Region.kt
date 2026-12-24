package pl.lunatracker.app.maps

import java.util.Locale
import pl.lunatracker.app.maps.Area.*

internal enum class Area { COUNTRY, PROVINCE, CITY }

internal enum class DownloadGroup(val country: Region?) {
    POLAND(Region.POLAND), UKRAINE(Region.UKRAINE), OTHER(null);

    fun includes(region: Region): Boolean =
        if (country != null) region.iso == country.iso
        else region.area == COUNTRY && entries.none { it.country == region }
}

/** Fixed BBBike catalog. Names are local UI labels; only the publisher's ASCII slug enters URLs.
 * Approximate decimal MB are for browsing offline, not validation of a periodically updated ZIP. */
internal enum class Region(
    val slug: String, val approxMB: Int, val iso: String, val area: Area = COUNTRY, private val label: String = "",
) {
    POLAND("poland", 1573, "PL"),
    UKRAINE("ukraine", 916, "UA"),
    ALBANIA("albania", 45, "AL"),
    ANDORRA("andorra", 3, "AD"),
    AUSTRIA("austria", 538, "AT"),
    BELARUS("belarus", 367, "BY"),
    BELGIUM("belgium", 421, "BE"),
    BOSNIA("bosnia-herzegovina", 166, "BA"),
    BULGARIA("bulgaria", 174, "BG"),
    CROATIA("croatia", 175, "HR"),
    CYPRUS("cyprus", 28, "CY"),
    CZECHIA("czech-republic", 565, "CZ"),
    DENMARK("denmark", 314, "DK"),
    ESTONIA("estonia", 121, "EE"),
    FINLAND("finland", 892, "FI"),
    FRANCE("france", 2932, "FR"),
    GEORGIA("georgia", 90, "GE"),
    GERMANY("germany", 2851, "DE"),
    GREECE("greece", 243, "GR"),
    HUNGARY("hungary", 243, "HU"),
    ICELAND("iceland", 125, "IS"),
    IRELAND("ireland-and-northern-ireland", 278, "IE"),
    ITALY("italy", 1455, "IT"),
    KOSOVO("kosovo", 25, "XK"),
    LATVIA("latvia", 140, "LV"),
    LIECHTENSTEIN("liechtenstein", 2, "LI"),
    LITHUANIA("lithuania", 216, "LT"),
    LUXEMBOURG("luxembourg", 34, "LU"),
    NORTH_MACEDONIA("macedonia", 29, "MK"),
    MALTA("malta", 4, "MT"),
    MOLDOVA("moldova", 77, "MD"),
    MONACO("monaco", 1, "MC"),
    MONTENEGRO("montenegro", 31, "ME"),
    NETHERLANDS("netherlands", 714, "NL"),
    NORWAY("norway", 1511, "NO"),
    PORTUGAL("portugal", 306, "PT"),
    ROMANIA("romania", 332, "RO"),
    SERBIA("serbia", 178, "RS"),
    SLOVAKIA("slovakia", 226, "SK"),
    SLOVENIA("slovenia", 248, "SI"),
    SPAIN("spain", 1104, "ES"),
    SWEDEN("sweden", 1452, "SE"),
    SWITZERLAND("switzerland", 304, "CH"),
    TURKEY("turkey", 600, "TR"),
    UK("united-kingdom", 1424, "GB"),

    DOLNOSLASKIE("dolnoslaskie", 116, "PL", PROVINCE, "Dolnośląskie"),
    KUJAWSKO_POMORSKIE("kujawsko-pomorskie", 88, "PL", PROVINCE, "Kujawsko-pomorskie"),
    LUBELSKIE("lubelskie", 108, "PL", PROVINCE, "Lubelskie"),
    LUBUSKIE("lubuskie", 54, "PL", PROVINCE, "Lubuskie"),
    LODZKIE("lodzkie", 112, "PL", PROVINCE, "Łódzkie"),
    MALOPOLSKIE("malopolskie", 136, "PL", PROVINCE, "Małopolskie"),
    MAZOWIECKIE("mazowieckie", 229, "PL", PROVINCE, "Mazowieckie"),
    OPOLSKIE("opolskie", 41, "PL", PROVINCE, "Opolskie"),
    PODKARPACKIE("podkarpackie", 123, "PL", PROVINCE, "Podkarpackie"),
    PODLASKIE("podlaskie", 74, "PL", PROVINCE, "Podlaskie"),
    POMORSKIE("pomorskie", 88, "PL", PROVINCE, "Pomorskie"),
    SLASKIE("slaskie", 118, "PL", PROVINCE, "Śląskie"),
    SWIETOKRZYSKIE("swietokrzyskie", 73, "PL", PROVINCE, "Świętokrzyskie"),
    WARMINSKO_MAZURSKIE("warminsko-mazurskie", 78, "PL", PROVINCE, "Warmińsko-mazurskie"),
    WIELKOPOLSKIE("wielkopolskie", 116, "PL", PROVINCE, "Wielkopolskie"),
    ZACHODNIOPOMORSKIE("zachodniopomorskie", 80, "PL", PROVINCE, "Zachodniopomorskie"),

    GDANSK("Gdansk", 18, "PL", CITY, "Gdańsk"),
    GLIWICE("Gliwice", 10, "PL", CITY, "Gliwice"),
    KATOWICE("Katowice", 19, "PL", CITY, "Katowice"),
    CRACOW("Cracow", 19, "PL", CITY, "Kraków"),
    LODZ("Lodz", 21, "PL", CITY, "Łódź"),
    POZNAN("Poznan", 19, "PL", CITY, "Poznań"),
    SZCZECIN("Szczecin", 9, "PL", CITY, "Szczecin"),
    WARSAW("Warsaw", 57, "PL", CITY, "Warszawa"),
    WROCLAW("Wroclaw", 16, "PL", CITY, "Wrocław"),
    KYIV("Kiew", 15, "UA", CITY, "Kyiv");

    fun title(locale: Locale): String = when (this) {
        KYIV -> if (locale.language == "pl") "Kijów (Київ)" else "Kyiv (Київ)"
        IRELAND -> if (locale.language == "pl") "Irlandia i Irlandia Północna" else "Ireland and Northern Ireland"
        else -> label.ifEmpty { Locale.Builder().setRegion(iso).build().getDisplayCountry(locale) }
    }

    val url: String get() {
        val base = when (area) {
            COUNTRY -> "https://data.bbbike.org/osm/pmtiles/region/europe"
            PROVINCE -> "https://data.bbbike.org/osm/pmtiles/region/europe/poland"
            CITY -> "https://download.bbbike.org/osm/bbbike"
        }
        return "$base/$slug/$slug.osm.pmtiles-shortbread.zip"
    }

    val maxBytes: Long get() = when (area) {
        COUNTRY -> 4096L
        PROVINCE -> 512L
        CITY -> 64L
    } * 1024 * 1024
}

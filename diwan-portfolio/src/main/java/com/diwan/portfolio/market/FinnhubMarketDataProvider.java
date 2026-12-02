package com.diwan.portfolio.market;

import com.diwan.portfolio.domain.AssetType;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * <a href="https://finnhub.io/docs/api">Finnhub</a>: /quote, /search, /stock/profile2 and /company-news.
 * The free plan covers US listings well and other markets poorly; it is limited to 60 calls per minute, so
 * calls are spaced out ({@link RateLimiter}). The API key goes in the X-Finnhub-Token header (never in the
 * URL, so it cannot end up in access logs).
 */
public class FinnhubMarketDataProvider implements MarketDataProvider {

    private static final Logger log = LoggerFactory.getLogger(FinnhubMarketDataProvider.class);
    private static final Pattern ABOUT_GOLD = Pattern.compile("\\b(gold|bullion|xau)\\b", Pattern.CASE_INSENSITIVE);

    private final RestClient http;
    private final RateLimiter limiter;

    public FinnhubMarketDataProvider(RestClient.Builder builder, String baseUrl, String apiKey, int callsPerMinute) {
        this.http = builder.baseUrl(baseUrl).defaultHeader("X-Finnhub-Token", apiKey).build();
        this.limiter = new RateLimiter(callsPerMinute);
    }

    @Override
    public String name() {
        return "finnhub";
    }

    @Override
    public Optional<Quote> quote(String symbol) {
        return call("quote " + symbol, client -> client.get()
                .uri(b -> b.path("/quote").queryParam("symbol", symbol).build())
                .retrieve().body(JsonNode.class))
                .filter(n -> n.path("t").asLong() > 0 && n.path("c").asDouble() > 0) // unknown symbol: all zeros
                .map(n -> new Quote(
                        decimal(n, "c"), decimal(n, "pc"), decimal(n, "d"), decimal(n, "dp"),
                        decimal(n, "h"), decimal(n, "l"), Instant.ofEpochSecond(n.path("t").asLong())));
    }

    @Override
    public List<SymbolMatch> search(String query) {
        return call("search", client -> client.get()
                .uri(b -> b.path("/search").queryParam("q", query).build())
                .retrieve().body(JsonNode.class))
                .map(n -> {
                    List<SymbolMatch> out = new ArrayList<>();
                    for (JsonNode r : n.path("result")) {
                        out.add(new SymbolMatch(r.path("symbol").asText(), r.path("description").asText(),
                                r.path("type").asText(null)));
                        if (out.size() == 20) break;
                    }
                    return out;
                }).orElse(List.of());
    }

    @Override
    public Optional<Profile> profile(String symbol) {
        Optional<JsonNode> node = call("profile " + symbol, client -> client.get()
                .uri(b -> b.path("/stock/profile2").queryParam("symbol", symbol).build())
                .retrieve().body(JsonNode.class));
        if (node.isPresent() && node.get().hasNonNull("name")) {
            JsonNode n = node.get();
            String exchange = n.path("exchange").asText(null);
            String country = n.path("country").asText(null);
            String currency = n.path("currency").asText(null);
            // profile2 describes the company (home country, main exchange, reporting currency), not the listing
            // the symbol names: TSM, the NYSE ADR, comes back as TW / "TAIWAN STOCK EXCHANGE" / TWD although
            // /quote gives its NYSE price in USD.
            if (isUsListing(symbol) || isUsExchange(exchange)) {
                country = "US";
                currency = "USD";
            }
            return Optional.of(new Profile(symbol, n.path("name").asText(null), exchange,
                    country == null ? null : country.toUpperCase(Locale.ROOT), currency, AssetType.STOCK));
        }
        // ETFs, funds and most non-US symbols have no free profile: accept the symbol when it has a quote
        boolean us = isUsListing(symbol);
        return quote(symbol).map(q -> new Profile(symbol, null, null, us ? "US" : null, us ? "USD" : null, null));
    }

    private static final Pattern US_EXCHANGE =
            Pattern.compile("\\b(NASDAQ|NEW YORK STOCK EXCHANGE|NYSE|BATS|CBOE|OTC)\\b", Pattern.CASE_INSENSITIVE);

    /** Finnhub gives every non-US listing a market suffix (2330.TW, SHOP.TO, BINANCE:BTCUSDT); none means US. */
    static boolean isUsListing(String symbol) {
        return symbol.indexOf('.') < 0 && symbol.indexOf(':') < 0;
    }

    /** US class shares keep a dot (BRK.B); Finnhub names US venues "NASDAQ NMS - GLOBAL MARKET", "NYSE MKT LLC"... */
    static boolean isUsExchange(String exchange) {
        return exchange != null && US_EXCHANGE.matcher(exchange).find();
    }

    @Override
    public List<NewsItem> news(String symbol, LocalDate from, LocalDate to) {
        List<NewsItem> company = articles("news " + symbol, client -> client.get()
                .uri(b -> b.path("/company-news").queryParam("symbol", symbol)
                        .queryParam("from", from.toString()).queryParam("to", to.toString()).build())
                .retrieve().body(JsonNode.class));
        return Gold.NEWS_SYMBOL.equals(symbol) ? withGeneralGoldNews(company) : company;
    }

    /** The gold fund's own feed is thin: most gold stories are in the general market news. */
    private List<NewsItem> withGeneralGoldNews(List<NewsItem> company) {
        Map<String, NewsItem> byUrl = new LinkedHashMap<>();
        company.forEach(a -> byUrl.put(a.url(), a));
        articles("general news", client -> client.get()
                .uri(b -> b.path("/news").queryParam("category", "general").build())
                .retrieve().body(JsonNode.class)).stream()
                .filter(a -> ABOUT_GOLD.matcher(a.headline() + " " + a.summary()).find())
                .forEach(a -> byUrl.putIfAbsent(a.url(), a));
        return List.copyOf(byUrl.values());
    }

    private List<NewsItem> articles(String what, Function<RestClient, JsonNode> request) {
        return call(what, request)
                .map(n -> {
                    List<NewsItem> out = new ArrayList<>();
                    for (JsonNode a : n) {
                        String url = a.path("url").asText("");
                        String headline = a.path("headline").asText("");
                        if (url.isBlank() || headline.isBlank()) continue;
                        out.add(new NewsItem(url, headline, blankToNull(a.path("summary").asText(null)),
                                a.path("source").asText(null), blankToNull(a.path("image").asText(null)),
                                Instant.ofEpochSecond(a.path("datetime").asLong()), "en"));
                    }
                    return out;
                }).orElse(List.of());
    }

    private Optional<JsonNode> call(String what, Function<RestClient, JsonNode> request) {
        limiter.acquire();
        try {
            return Optional.ofNullable(request.apply(http));
        } catch (RestClientResponseException e) {
            log.warn("[Finnhub] {} failed: HTTP {}", what, e.getStatusCode().value());
        } catch (RestClientException e) {
            log.warn("[Finnhub] {} failed: {}", what, e.getMessage());
        }
        return Optional.empty();
    }

    private static BigDecimal decimal(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.decimalValue();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}

-- Finnhub's company profile gave the company's home country and reporting currency, not the listing's, so a
-- US-listed foreign company (TSM, an ADR on the NYSE) was stored as TW/TWD although its quote is in USD.
-- Instruments listed on a US exchange are US and USD.

UPDATE instrument
   SET country_code = 'US', currency = 'USD'
 WHERE (exchange LIKE '%NASDAQ%' OR exchange LIKE '%NEW YORK STOCK EXCHANGE%' OR exchange LIKE '%NYSE%'
        OR exchange LIKE '%BATS%' OR exchange LIKE '%CBOE%' OR exchange LIKE 'OTC%')
   AND (country_code IS NULL OR country_code <> 'US' OR currency IS NULL OR currency <> 'USD');

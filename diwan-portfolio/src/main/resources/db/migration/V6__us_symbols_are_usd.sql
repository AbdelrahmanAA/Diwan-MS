-- V5 matched on the exchange, but Finnhub's profile names the company's main exchange: TSM (the NYSE ADR) is
-- stored with "TAIWAN STOCK EXCHANGE", TW and TWD. A Finnhub symbol without a market suffix is the US listing
-- and is quoted in USD. Saudi (.SR), other suffixed markets and gold (GOLD-24K...) are not plain symbols.

UPDATE instrument
   SET country_code = 'US', currency = 'USD'
 WHERE symbol REGEXP '^[A-Z0-9]+$'
   AND (country_code IS NULL OR country_code <> 'US' OR currency IS NULL OR currency <> 'USD');

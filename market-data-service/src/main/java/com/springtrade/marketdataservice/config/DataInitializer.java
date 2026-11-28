package com.springtrade.marketdataservice.config;

import com.springtrade.marketdataservice.entity.Stock;
import com.springtrade.marketdataservice.repository.StockRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

@Component
@Slf4j
@RequiredArgsConstructor
@Order(1)
public class DataInitializer implements CommandLineRunner {

    private final StockRepository stockRepository;

    @Override
    public void run(String... args) throws Exception {
        if (stockRepository.count() > 0) {
            log.info("Stock data already initialized. Skipping initialization.");
            return;
        }

        log.info("Initializing stock data...");

        List<Stock> stocks = List.of(

                // US Stocks
                new Stock("AAPL", "Apple Inc.", BigDecimal.valueOf(150.00), "NASDAQ", "USD", true),
                new Stock("GOOG", "Alphabet Inc.", BigDecimal.valueOf(132.00), "NASDAQ", "USD", true),
                new Stock("AMZN", "Amazon.com, Inc.", BigDecimal.valueOf(100.00), "NASDAQ", "USD", true),
                new Stock("MSFT", "Microsoft Corporation", BigDecimal.valueOf(87.00), "NASDAQ", "USD", true),
                new Stock("TSLA", "Tesla, Inc.", BigDecimal.valueOf(167.00), "NASDAQ", "USD", true),
                new Stock("NVDA", "NVIDIA Corporation", BigDecimal.valueOf(156.00), "NASDAQ", "USD", true),


                // Indian Stocks
                new Stock("RELIANCE", "Reliance Industries Limited", BigDecimal.valueOf(2000.00), "NSE", "INR", true),
                new Stock("TCS", "Tata Consultancy Services Limited", BigDecimal.valueOf(3500.00), "NSE", "INR", true),
                new Stock("INFY", "Infosys Limited", BigDecimal.valueOf(1500.00), "NSE", "INR", true),
                new Stock("HDFCBANK", "HDFC Bank Limited", BigDecimal.valueOf(1500.00), "NSE", "INR", true),
                new Stock("ICICIBANK", "ICICI Bank Limited", BigDecimal.valueOf(800.00), "NSE", "INR", true),
                new Stock("BHARTIARTL", "Bharti Airtel Limited", BigDecimal.valueOf(700.00), "NSE", "INR", true)
        );

        stockRepository.saveAll(stocks);
        log.info("Stock data initialization completed. Total stocks initialized: {}", stocks.size());
    }
}

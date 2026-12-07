package io.github.crowbett.cardsim;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class CardsimApplication {

    public static void main(String[] args) {
        SpringApplication.run(CardsimApplication.class, args);
    }
}

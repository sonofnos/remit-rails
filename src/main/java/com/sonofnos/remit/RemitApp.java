package com.sonofnos.remit;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class RemitApp {
    public static void main(String[] args) {
        SpringApplication.run(RemitApp.class, args);
    }
}

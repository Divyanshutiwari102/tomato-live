package com.rideapp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Single deployable JAR entry point. Scheduling is enabled because dispatch
 * (offer sweeper, re-dispatch) runs on app JVM threads, never inside HTTP.
 */
@SpringBootApplication
@EnableScheduling
public class RideAppApplication {

  public static void main(String[] args) {
    SpringApplication.run(RideAppApplication.class, args);
  }
}

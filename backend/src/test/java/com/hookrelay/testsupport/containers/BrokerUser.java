package com.hookrelay.testsupport.containers;

/**
 * A RabbitMQ user created on the shared test broker for one test.
 *
 * @param username the generated user name ({@code hr_<prefix>_<8 hex>})
 * @param password the generated password (32 hex digits); never printed by {@link #toString()}
 */
public record BrokerUser(String username, String password) {

  @Override
  public String toString() {
    return "BrokerUser[username=" + username + "]";
  }
}

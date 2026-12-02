package com.hookrelay.testsupport.containers;

/**
 * A PostgreSQL database created on the shared test server for one Spring context or test class.
 *
 * @param name the generated database name ({@code hr_<prefix>_<8 hex>})
 * @param jdbcUrl JDBC URL of the database on the shared server
 * @param username the server's (container) user
 * @param password the server's (container) password
 */
public record IsolatedDatabase(String name, String jdbcUrl, String username, String password) {

  @Override
  public String toString() {
    return "IsolatedDatabase[name=" + name + ", jdbcUrl=" + jdbcUrl + "]";
  }
}

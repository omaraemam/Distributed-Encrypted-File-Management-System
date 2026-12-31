module com.mycompany.javafxapplication1 {
    // JavaFX
    requires javafx.controls;
    requires javafx.fxml;
    requires javafx.graphics;
    requires javafx.base;

    // Libraries
    requires com.google.gson;
    requires org.eclipse.paho.client.mqttv3;

    // JDK modules
    requires java.net.http;
    requires java.prefs;
    requires java.logging;
    requires java.sql;
    requires java.base;
    requires javafx.web;

    // Allow reflection for FXML and Gson
    
    opens com.mycompany.javafxapplication1 to javafx.fxml, com.google.gson;

    // Export package for public API
    exports com.mycompany.javafxapplication1;
}
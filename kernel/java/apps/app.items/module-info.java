module app.items {
    requires jvmos.kernel;
    provides jvmos.api.App with app.items.ItemsApp;
}

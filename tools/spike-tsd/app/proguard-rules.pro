# Room и Compose приносят свои правила R8.

# ML Kit (bundled) создаёт регистраторы компонентов по имени из манифеста через конструктор без аргументов.
# Правило firebase-components «-keep class * implements ComponentRegistrar» в полном режиме R8 (по умолчанию в AGP 9)
# конструктор не сохраняет — R8 его удалял, и выбор ML Kit ронял release-сборку (0.2.0). Debug (без R8) не падал.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }

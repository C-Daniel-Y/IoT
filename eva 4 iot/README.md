# Caja Fuerte IoT

Evaluación 4 de Aplicaciones Móviles para IoT. El Arduino Uno controla los componentes físicos. El ESP32 se comunica con el Uno por UART y con la aplicación Android por Wi-Fi.

## Configuración

1. Abre la carpeta `android` en Android Studio. Para usar Firebase, agrega tu archivo `google-services.json` en `android/app/` para el paquete `cl.ti3042.cajafuerte`. El proyecto usa Firebase Authentication con correo y contraseña y Cloud Firestore.
2. Abre `caja_fuerte_uno/caja_fuerte_uno.ino` en Arduino IDE. Selecciona Arduino Uno e instala Keypad, LiquidCrystal_I2C, MFRC522 y Servo.
3. Copia `caja_fuerte_esp32/claves_ejemplo.h` como `claves_locales.h` en la misma carpeta y completa los valores con tus propias claves. Abre `caja_fuerte_esp32/caja_fuerte_esp32.ino` y selecciona la placa ESP32.
4. Para probar el montaje, conecta ambas placas por UART a 115200 baudios, con tierra común y adaptación de nivel de 5 V a 3,3 V en la entrada RX2 del ESP32. En el celular, inicia sesión con Internet y luego conéctate a la red de la caja.

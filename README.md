# Fake Location
# Fake GPS for Android

A powerful and user-friendly Android application for mocking location with advanced simulation features.

[繁體中文](#繁體中文) | [English](#english)

---

## English

### Features
- **Fake Location**: Easily set your device's location to any coordinates.
- **Random Drift**: Simulates realistic human movement by slightly shifting location and altitude every 2 seconds.
- **Altitude Support**: Choose between manual altitude input or fetching real altitude from your current location.
- **Google Play Services Integration**: Option to use Fused Location Provider for more consistent location updates.
- **Auto-Stop Timer**: Set a specific duration after which the mocking service will automatically stop.
- **Auto-Start on Launch**: Automatically resume mocking with your last saved location when the app is opened.
- **Persistent Notification**: A non-dismissible foreground service notification that tracks status and displays the remaining time for auto-stop.
- **System Integration**: One-click access to Developer Options (Mock App Selection) and Battery Optimization settings.

### Prerequisites
1. **Enable Developer Options**: Go to Settings > About Phone > Tap "Build Number" 7 times.
2. **Select mock location app**: In Developer Options, find "Select mock location app" and choose **Fake Location**.
3. **Grant Permissions**: The app requires Location and Notification permissions to function correctly.
4. **Battery Optimization**: It is recommended to exclude this app from battery optimization to prevent the service from being killed in the background.

---

## 繁體中文

### 功能特點
- **虛擬定位**：輕鬆將裝置定位修改至任何指定座標。
- **隨機漂移**：每 2 秒微調位置與高度，模擬真實的人類移動行為。
- **高度支援**：支援手動輸入高度，或從目前位置獲取真實高度。
- **Google Play 服務整合**：可選擇透過 Fused Location Provider 獲取更穩定、準確的定位更新。
- **自動停止計時器**：設定特定時間，時間到後自動停止模擬服務。
- **啟動時自動開始**：開啟 App 時自動以最後一次儲存的位置開始模擬。
- **常駐通知欄**：具備「划不掉」特性的前景服務通知，可即時查看狀態並顯示自動停止的剩餘時間。
- **系統整合**：提供一鍵跳轉開發人員選項（選取模擬位置應用程式）及電池最佳化設定。

### 使用前準備
1. **開啟開發人員選項**：前往「設定」>「關於手機」> 連續點擊「版本號碼」7 次。
2. **選取模擬位置應用程式**：在「開發人員選項」中，找到「選取模擬位置應用程式」並選擇 **Fake Location**。
3. **授予權限**：App 需要位置與通知權限才能正常運作。
4. **電池最佳化**：建議將此 App 加入忽略電池最佳化清單，以防止服務在背景被系統中斷。

## License / 授權

This project is licensed under the [MIT License](LICENSE). / 本專案採用 [MIT 授權條款](LICENSE)。

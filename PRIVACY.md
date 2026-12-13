# Privacy Policy for World Radio Auto

**Effective date:** December 13, 2026  
**Developer:** Claudiu Roata (`world-radio-auto`)

## Overview
World Radio Auto is an open-source internet radio player for Android and Android Auto. Your privacy is respected by design: the app does not require an account, does not include advertising or third-party analytics SDKs, and does not operate developer-controlled backend servers.

## Data Stored Locally on Your Device
All user data created in World Radio Auto stays locally on your device:
- **Stations database (Room):** Your starred (favorite) stations, recently played history, and hidden stations.
- **Preferences (`SharedPreferences`):** Optional manual country/city selection and local diagnostic event logs stored in app-private storage (which you can view, copy, or clear from the Diagnostics dialog).

Uninstalling the app removes this locally stored data from your device.

## Network Requests & Third-Party Services
To discover stations, display station artwork, and play audio streams, the app makes standard network requests directly from your device to:
- **Radio Browser API (`radio-browser.info` mirrors):** Searches public radio station directories by country, popularity, or search query, and reports station playback clicks to the public Radio Browser directory.
- **Third-Party Radio Broadcasters & Artwork Hosts:** Streams live audio URLs and station icons (`favicon`) directly from the respective broadcasters and CDNs you choose to browse or play.

As with any internet connection, those third-party servers receive your IP address and standard HTTP request headers (such as user agent) when your device connects to them.

## Data Sharing & Selling
World Radio Auto does not sell, rent, or share personal data with third parties, data brokers, or advertisers.

## Children's Privacy
World Radio Auto is a general-audience radio directory player and does not knowingly collect personal information from children.

## Contact
If you have questions about this privacy policy or the app, please open an issue in the repository:  
https://github.com/claudiuroata/world-radio-auto/issues

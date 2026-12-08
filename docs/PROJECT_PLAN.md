# Cowlitz Coin — Project Plan

## Product purpose

Build an Android-first tool for tracking collectibles sold during Whatnot and TikTok Live streams, connecting each sale to inventory cost so profit and loss can be calculated accurately.

## Foundation 0.1: local-first structure

### 1. Dashboard
- Sales totals and profit summaries.
- Recent activity.
- Quick access to pending sales and inventory cost lookup.

### 2. Live Monitor
- Initial screen for monitoring a supported live-sale session.
- Recognition integration comes after the local data model and review workflow are stable.

### 3. Pending Sales
- Hold captured sales for review.
- Allow edits to item description, sold price, buyer, platform, and sale time.
- Support confirming, correcting, or rejecting a capture.

### 4. Sales History
- Search and review completed sales.
- Show sale price, matched cost, and profit or loss.
- Support individual items and grouped sales.

### 5. Cost Lookup
- Store inventory items and purchase costs.
- Match sold items to known inventory.
- Allow manual correction when a match is uncertain.

### 6. Settings
- App preferences and data-management options.

## Core data concepts

- **Inventory item:** item identity, description, purchase cost, and optional notes.
- **Sale:** item or grouped items, sold price, buyer, platform, timestamp, and linked cost.
- **Pending capture:** unconfirmed recognition result that can be edited before becoming a sale.
- **Correction:** user-confirmed change that can inform future matching.

## Implementation order

1. Establish the Android project structure and local database.
2. Implement inventory and cost lookup.
3. Implement manual sale entry and grouped sales.
4. Implement pending review and editing.
5. Implement sales history and profit calculations.
6. Build dashboard summaries.
7. Add live-screen recognition for supported platforms.
8. Improve recognition using reviewed corrections.

## Guardrails

- Keep Cowlitz Coin entirely separate from Givvy Goblin.
- Do not require a PC for ordinary project use or testing where avoidable.
- Never silently finalize low-confidence recognition.
- Preserve original capture details when a user edits a result.
- Prioritize reliable records and correct profit calculations over flashy automation.

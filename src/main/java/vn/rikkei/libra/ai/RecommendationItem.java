package vn.rikkei.libra.ai;

public record RecommendationItem(
        Long bookId,
        String title,
        String author,
        String reason) {
}

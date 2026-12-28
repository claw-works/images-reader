class ImageError(Exception):
    """A failure that is safe to report to the caller as (code, message)."""

    def __init__(self, code: str, message: str):
        super().__init__(f"{code}: {message}")
        self.code = code
        self.message = message

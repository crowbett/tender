/**
 * A card provider simulator. It holds authorisations in memory, answers idempotency keys like a real provider, signs
 * the callbacks it sends, and takes faults per test card so tender's tests can make it slow, fail or time out.
 */
@NullMarked
package io.github.crowbett.cardsim;

import org.jspecify.annotations.NullMarked;

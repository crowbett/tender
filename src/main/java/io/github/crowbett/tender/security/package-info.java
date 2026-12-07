/**
 * Who is calling: merchants and operators authenticate with API keys, a public prefix plus a secret that tender keeps
 * only as a SHA-256 hash. {@link io.github.crowbett.tender.security.Caller} is the authenticated principal and {@link
 * io.github.crowbett.tender.security.ApiKeys} issues keys.
 */
@NullMarked
package io.github.crowbett.tender.security;

import org.jspecify.annotations.NullMarked;

package com.bento.crm.partner.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * What a form on one of our own websites sends when a visitor asks to be contacted (a demo
 * request, a contact form). Deliberately narrow: a site can name the visitor and what they asked
 * for, never a stage, an owner, a score or a deal value.
 *
 * @param interest  what the visitor picked on the form, e.g. the plan they clicked
 * @param brand     name of the product line the page sells; an unknown name leaves the lead without one
 * @param form      which form this came from, e.g. {@code vocaldent-demo}
 * @param sourceUrl the page the form sits on
 */
public record WebsiteLeadRequest(
        @NotBlank @Size(max = 120) String name,
        @NotBlank @Email @Size(max = 254) String email,
        @Size(max = 40) String phone,
        @Size(max = 160) String company,
        @Size(max = 2000) String message,
        @Size(max = 80) String interest,
        @Size(max = 80) String brand,
        @Size(max = 60) String form,
        @JsonProperty("source_url") @Size(max = 500) String sourceUrl) {
}
